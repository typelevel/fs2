/*
 * Copyright (c) 2013 Functional Streams for Scala
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package fs2
package io.net
package tls

import cats.effect.kernel.Async
import cats.effect.kernel.Poll
import cats.effect.kernel.Resource
import cats.effect.std.Supervisor
import cats.effect.syntax.all._
import cats.syntax.all._
import fs2.io.internal.ResizableBuffer
import scodec.bits.ByteVector

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration._
import scala.scalanative.libc
import scala.scalanative.posix
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

import s2n._
import s2nutil.{toPtr => toPtr_, _}

private[tls] trait S2nConnection[F[_]] {

  def handshake: F[Unit]

  def read(n: Int): F[Option[Chunk[Byte]]]

  def write(bytes: Chunk[Byte]): Stream[F, Int]

  def shutdown: F[Unit]

  def applicationProtocol: F[String]

  def session: F[SSLSession]

  def peerCertificates: F[List[ByteVector]]

}

private[tls] object S2nConnection {
  def apply[F[_]](
      socket: Socket[F],
      clientMode: Boolean,
      config: S2nConfig,
      parameters: TLSParameters
  )(implicit F: Async[F]): Resource[F, S2nConnection[F]] =
    for {
      gcRoot <- mkGcRoot

      conn <- Resource.make(
        F.delay(guard(s2n_connection_new(if (clientMode) S2N_CLIENT.toUInt else S2N_SERVER.toUInt)))
      )(conn => F.delay(guard_(s2n_connection_free(conn))))

      _ <- F.delay(guard_(s2n_connection_set_config(conn, config.ptr))).toResource
      _ <- parameters.configure(conn)
      _ <- F.delay {
        guard_(s2n_connection_set_blinding(conn, S2N_SELF_SERVICE_BLINDING.toUInt))
      }.toResource

      privateKeyTasks <- F.delay(new AtomicReference[F[Unit]](F.unit)).toResource
      privateKeyCleanupTasks <- F.delay(new AtomicReference[F[Unit]](F.unit)).toResource
      _ <- Resource.eval {
        F.delay {
          val ctx = ConnectionContext(privateKeyTasks, privateKeyCleanupTasks, F)
          guard_(s2n_connection_set_ctx(conn, toPtr_(ctx)))
          gcRoot.add(ctx)
        }
      }

      readBuffer <- ResizableBuffer[F](8192)

      recvBuffer <- Resource.eval {
        F.delay(new AtomicReference[Option[ByteVector]](Some(ByteVector.empty)))
      }
      readTasks <- F.delay(new AtomicReference[F[Unit]](F.unit)).toResource
      _ <- Resource.eval {
        F.delay {
          val ctx = RecvCallbackContext(recvBuffer, readTasks, socket, F)
          guard_(s2n_connection_set_recv_ctx(conn, toPtr_(ctx)))
          guard_(s2n_connection_set_recv_cb(conn, recvCallback[F](_, _, _)))
          gcRoot.add(ctx)
        }
      }

      // So no socket write outlives the connection, e.g. after a canceled handshake
      socketWrites <- Supervisor[F](await = false)
      sendBuffer <- F.delay(new SendBuffer).toResource
      // A socket write later operations must wait for. Its failure is kept, as the peer can't
      // decrypt anything after a lost record
      lastSend <- F.delay(new AtomicReference[F[Unit]](F.unit)).toResource
      _ <- Resource.eval {
        F.delay {
          guard_(s2n_connection_set_send_ctx(conn, toPtr_(sendBuffer)))
          guard_(s2n_connection_set_send_cb(conn, sendCallback(_, _, _)))
          gcRoot.add(sendBuffer)
        }
      }

    } yield new S2nConnection[F] {

      private val exactSocket = S2nConnection.exactSocket(socket)

      // s2n counts encrypted bytes as sent, so they must reach the socket exactly once even if the
      // caller is canceled. Canceling stops the wait, not the write.
      // See https://github.com/aws/s2n-tls/blob/v1.7.12/api/s2n.h#L1878-L1879
      private val flush: F[Unit] =
        F.uncancelable { poll =>
          F.delay(lastSend.get).flatMap { last =>
            poll(last) *> F.delay(lastSend.compareAndSet(last, F.unit))
          } *> sendBuffered(poll)
        }

      // Call inside uncancelable, once the previous socket write has finished
      private def sendBuffered(poll: Poll[F]): F[Unit] =
        exactSocket match {
          // No fiber per write: a cancel leaves exactly the unsent bytes, for a background write
          case Some(fdSocket) =>
            F.delay(sendBuffer.isEmpty).flatMap { empty =>
              if (empty) F.unit
              else
                poll(fdSocket.writeExactly(sendBuffer))
                  .onCancel(startSocketWrite.void)
                  .onError { case e => F.delay(lastSend.set(F.raiseError(e))) }
            }
          // Other sockets report progress only after writing, so a cancel could lose it. Write on
          // a fiber the cancel doesn't reach instead.
          case None =>
            startSocketWrite.flatMap(poll(_))
        }

      private val startSocketWrite: F[F[Unit]] =
        F.delay(sendBuffer.takeAll()).flatMap { bytes =>
          if (bytes.isEmpty) F.pure(F.unit)
          else
            socketWrites.supervise(socket.write(bytes)).flatMap { fiber =>
              val await = fiber.joinWith(
                F.raiseError(new SSLException("Cannot write, as the connection was released"))
              )
              F.delay(lastSend.set(await)).as(await)
            }
        }

      def handshake =
        F.delay {
          readTasks.set(F.unit)
          privateKeyTasks.set(F.unit)
          privateKeyCleanupTasks.set(F.unit)
          val blocked = stackalloc[s2n_blocked_status]()
          guard_(s2n_negotiate(conn, blocked))
          !blocked
        }.guaranteeCase { oc =>
          blindingSleep.whenA(oc.isError)
        }.productL {
          val reads = F.delay(readTasks.get).flatten
          val pkeyOps = F.delay(privateKeyTasks.get).flatten
          reads.both(flush).both(pkeyOps)
        }.guarantee {
          F.delay(privateKeyCleanupTasks.get).flatten
        }.iterateUntil(_.toInt == S2N_NOT_BLOCKED) *>
          F.delay(guard_(s2n_connection_free_handshake(conn)))

      def read(n: Int) = readBuffer.get(n).use { buf =>
        def go(i: Int): F[Option[Chunk[Byte]]] =
          F.delay {
            readTasks.set(F.unit)
            val blocked = stackalloc[s2n_blocked_status]()
            val readed = guard(s2n_recv(conn, buf + i.toLong, (n - i).toCSSize, blocked))
            (!blocked, Math.max(readed, 0))
          }.guaranteeCase { oc =>
            blindingSleep.whenA(oc.isError)
          }.productL(F.delay(readTasks.get).flatten)
            .flatMap { case (blocked, readed) =>
              val total = i + readed

              def chunk: F[Option[Chunk[Byte]]] =
                F.pure(Some(Chunk.fromBytePtr(buf, total)))

              if (total >= n)
                chunk
              else if (blocked.toInt == S2N_NOT_BLOCKED) {
                if (total > 0)
                  chunk
                else
                  F.pure(None)
              } else go(total)
            }
        go(0)
      }

      def write(bytes: Chunk[Byte]): Stream[F, Int] = {
        val Chunk.ArraySlice(buf, offset, n) = bytes.toArraySlice

        // A canceled write still sends the slices already encrypted, so the peer gets a prefix
        def go(i: Int): Pull[F, Int, Unit] = {
          val len = Math.min(n - i, MaxSlice)
          Pull
            .eval {
              // Uncancelable until the socket write starts, so a cancel can't strand a slice
              flush *> F.uncancelable { poll =>
                F.delay {
                  val blocked = stackalloc[s2n_blocked_status]()
                  val wrote =
                    guard(s2n_send(conn, buf.atUnsafe(offset + i), len.toCSSize, blocked))
                  // The send callback accepts every record, so s2n never stops partway
                  if (wrote < len)
                    throw new SSLException(s"s2n sent $wrote of $len bytes")
                  wrote
                } <* sendBuffered(poll)
              }
            }
            .flatMap { wrote =>
              val total = i + wrote
              Pull.output1(wrote) >> go(total).unlessA(total >= n)
            }
        }

        go(0).stream
      }

      def shutdown =
        F.delay {
          readTasks.set(F.unit)
          val blocked = stackalloc[s2n_blocked_status]()
          guard_(s2n_shutdown(conn, blocked))
          !blocked
        }.guaranteeCase { oc =>
          blindingSleep.whenA(oc.isError)
        }.productL {
          val reads = F.delay(readTasks.get).flatten
          reads.both(flush)
        }.iterateUntil(_.toInt == S2N_NOT_BLOCKED)
          .void

      def applicationProtocol =
        F.delay(s2n_get_application_protocol(conn)).map {
          case null => ""
          case ptr  => fromCString(ptr)
        }

      def session = F.delay {
        val len = guard(s2n_connection_get_session_length(conn))
        val buf = new Array[Byte](len)
        val copied = guard(s2n_connection_get_session(conn, buf.atUnsafe(0), len.toUInt))
        new SSLSession(ByteVector.view(buf, 0, copied))
      }

      def peerCertificates = F.delay {
        val chain = guard(s2n_cert_chain_and_key_new())
        try
          // Fails when there is no verified peer chain: S2N_ERR_CERT_NOT_VALIDATED if the
          // peer sent no certificate, S2N_ERR_NULL if verification is disabled
          if (s2n_connection_get_peer_cert_chain(conn, chain) != S2N_SUCCESS) Nil
          else {
            val length = stackalloc[CUnsignedInt]()
            guard_(s2n_cert_chain_get_length(chain, length))
            val cert = stackalloc[Ptr[s2n_cert]]()
            val der = stackalloc[Ptr[Byte]]()
            val derLength = stackalloc[CUnsignedInt]()
            List.tabulate((!length).toInt) { i =>
              guard_(s2n_cert_chain_get_cert(chain, cert, i.toUInt))
              guard_(s2n_cert_get_der(!cert, der, derLength))
              // Copies, as `der` points into `chain`, which is freed below
              ByteVector.fromPtr(!der, (!derLength).toLong)
            }
          }
        finally guard_(s2n_cert_chain_and_key_free(chain))
      }

      private def blindingSleep: F[Unit] =
        F.delay(s2n_connection_get_delay(conn).toLong.nanos)
          .flatMap(delay => F.sleep(delay))
    }

  final case class ConnectionContext[F[_]](
      privateKeyTasks: AtomicReference[F[Unit]],
      privateKeyCleanupTasks: AtomicReference[F[Unit]],
      async: Async[F]
  )

  private final case class RecvCallbackContext[F[_]](
      recvBuffer: AtomicReference[Option[ByteVector]],
      readTasks: AtomicReference[F[Unit]],
      socket: Socket[F],
      async: Async[F]
  )

  private def recvCallback[F[_]](ioContext: Ptr[Byte], buf: Ptr[Byte], len: CUnsignedInt): CInt = {
    val ctx = fromPtr[RecvCallbackContext[F]](ioContext)
    import ctx._
    implicit val F = async

    val read = recvBuffer.getAndUpdate(_.map(_.drop(len.toLong))).map(_.take(len.toLong))

    read match {
      case Some(bytes) if bytes.nonEmpty =>
        bytes.copyToPtr(buf, 0)
        bytes.length.toInt
      case Some(_) =>
        val readTask =
          socket.read(len.toInt).flatMap(b => F.delay(recvBuffer.set(b.map(_.toByteVector)))).void
        readTasks.getAndUpdate(_ *> readTask)
        libc.errno.errno = posix.errno.EWOULDBLOCK
        S2N_FAILURE
      case None => 0
    }
  }

  // Bounds the send buffer
  private final val MaxSlice = 64 * 1024

  // So an idle connection doesn't keep a large buffer from its last write
  private final val MaxKeptBuffer = 4 * 1024

  // Unsynchronized, as only one operation uses it at a time: the handshake, then the holder of
  // the TLS socket's write mutex. s2n_recv never sends, and background writes take the bytes out.
  private final class SendBuffer extends FdPollingSocket.Outgoing {
    private[this] var bytes: Array[Byte] = null
    private[this] var start = 0
    private[this] var end = 0

    def array: Array[Byte] = bytes
    def offset: Int = start
    def length: Int = end - start
    def isEmpty: Boolean = start == end

    def append(ptr: Ptr[Byte], len: Int): Unit = {
      if (bytes eq null)
        bytes = new Array[Byte](Math.max(len, 1024))
      else if (end + len > bytes.length) {
        val grown = new Array[Byte](Math.max(bytes.length * 2, length + len))
        System.arraycopy(bytes, start, grown, 0, length)
        bytes = grown
        end = length
        start = 0
      }
      libc.string.memcpy(bytes.atUnsafe(0) + end.toLong, ptr, len.toCSize)
      end += len
    }

    def advance(written: Int): Unit = {
      start += written
      if (start == end) {
        if (bytes.length > MaxKeptBuffer) bytes = null
        start = 0
        end = 0
      }
    }

    // Hands over the array rather than copying it
    def takeAll(): Chunk[Byte] =
      if (isEmpty) Chunk.empty
      else {
        val taken = Chunk.array(bytes, start, length)
        bytes = null
        start = 0
        end = 0
        taken
      }
  }

  // Only FdPollingSocket can report exactly what it wrote. Wrappers, e.g. TLS in TLS, fall back.
  private[tls] def exactSocket[F[_]](socket: Socket[F]): Option[FdPollingSocket[F]] =
    socket match {
      case fdSocket: FdPollingSocket[F] => Some(fdSocket)
      case _                            => None
    }

  // Always accepts, so s2n_send never stops partway. s2n requires a send that did to be retried
  // with the same data, which a canceled write never does, and would skip that much of the next.
  // See https://github.com/aws/s2n-tls/blob/v1.7.12/docs/usage-guide/topics/ch07-io.md#L140-L143
  private def sendCallback(ioContext: Ptr[Byte], buf: Ptr[Byte], len: CUnsignedInt): CInt = {
    fromPtr[SendBuffer](ioContext).append(buf, len.toInt)
    len.toInt
  }

}
