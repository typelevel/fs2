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
package io
package net
package tls

import scala.concurrent.duration._

import cats.effect.Deferred
import cats.effect.FiberIO
import cats.effect.IO
import cats.effect.Outcome
import cats.syntax.all._
import com.comcast.ip4s._

import java.io.IOException

class TLSSocketSuite extends TLSSuite {
  override def munitIOTimeout = 1.minute

  group("TLSSocket") {
    group("google") {
      def googleSetup(version: String) =
        for {
          tlsContext <- Network[IO].tlsContext.systemResource
          socket <- Network[IO].connect(SocketAddress(host"google.com", port"443"))
          tlsSocket <- tlsContext
            .clientBuilder(socket)
            .withParameters(
              TLSParameters(
                serverName = "www.google.com".some,
                cipherPreferences = version.some
              )
            )
            .build
        } yield tlsSocket

      val googleDotCom = "GET / HTTP/1.1\r\nHost: www.google.com\r\n\r\n"
      val httpOk = "HTTP/1.1"

      def writesBeforeReading(protocol: String) =
        test(s"$protocol - client writes before reading") {
          Stream
            .resource(googleSetup(protocol))
            .flatMap { tlsSocket =>
              Stream(googleDotCom)
                .covary[IO]
                .through(text.utf8.encode)
                .through(tlsSocket.writes)
                .onFinalize(tlsSocket.endOfOutput) ++
                tlsSocket.reads
                  .through(text.utf8.decode)
                  .through(text.lines)
            }
            .head
            .compile
            .string
            .map(_.take(httpOk.length))
            .assertEquals(httpOk)
        }

      def readsBeforeWriting(protocol: String) =
        test(s"$protocol - client reads before writing") {
          Stream
            .resource(googleSetup(protocol))
            .flatMap { socket =>
              val send = Stream(googleDotCom)
                .through(text.utf8.encode)
                .through(socket.writes)
              val receive = socket.reads
                .through(text.utf8.decode)
                .through(text.lines)

              receive.concurrently(send.delayBy(100.millis))
            }
            .head
            .compile
            .string
            .map(_.take(httpOk.length))
            .assertEquals(httpOk)
        }

      // https://github.com/aws/s2n-tls/blob/8556f56bc6386dc8bfd8cceb6a38b97215a6f32e/docs/USAGE-GUIDE.md#security-policies
      List("default", "default_tls13" /*, "rfc9151"*/ ).foreach { protocol =>
        writesBeforeReading(protocol)
        readsBeforeWriting(protocol)
      }
    }

    test("echo") {
      val msg = Chunk.array(("Hello, world! " * 20000).getBytes)

      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO]
          .connect(serverSocket.address)
          .flatMap(
            tlsContext
              .clientBuilder(_)
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          )
      } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }

          client.concurrently(echoServer)
        }
        .compile
        .to(Chunk)
        .assertEquals(msg)
    }

    test("empty write") {
      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO]
          .connect(serverSocket.address)
          .flatMap(
            tlsContext
              .clientBuilder(_)
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          )
      } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(Chunk.empty))
          }

          client.concurrently(echoServer)
        }
        .compile
        .drain
    }

    test("error") {
      val msg = Chunk.array(("Hello, world! " * 20000).getBytes)

      val setup = for {
        tlsContext <- Network[IO].tlsContext.systemResource
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO]
          .connect(serverSocket.address)
          .flatMap(
            tlsContext
              .clientBuilder(_)
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          )
      } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }
          client.concurrently(echoServer)
        }
        .compile
        .to(Chunk)
        .intercept[SSLException]
    }

    test("mTLS client verification fails if client cannot authenticate") {
      val msg = Chunk.array(("Hello, world! " * 100).getBytes)

      val setup = for {
        serverContext <- testTlsContext
        clientContext <- testClientTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO]
          .connect(serverSocket.address)
          .flatMap(
            clientContext
              .clientBuilder(_)
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          )
      } yield serverSocket.accept.flatMap(s =>
        Stream.resource(
          serverContext
            .serverBuilder(s)
            .withParameters(TLSParameters(clientAuthType = CertAuthType.Required.some)) // mTLS
            .build
        )
      ) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }

          client.mask //
            .concurrently(echoServer)
        }
        .compile
        .to(Chunk)
        .intercept[SSLException]
    }

    test("mTLS client verification happy-path") {
      val msg = Chunk.array(("Hello, world! " * 100).getBytes)

      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO]
          .connect(serverSocket.address)
          .flatMap(
            tlsContext
              .clientBuilder(_)
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          )
      } yield serverSocket.accept.flatMap(s =>
        Stream.resource(
          tlsContext
            .serverBuilder(s)
            .withParameters(TLSParameters(clientAuthType = CertAuthType.Required.some)) // mTLS
            .build
        )
      ) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }

          client.concurrently(echoServer)
        }
        .compile
        .to(Chunk)
    }

    test("echo insecure client") {
      val msg = Chunk.array(("Hello, world! " * 20000).getBytes)

      val setup = for {
        clientContext <- Network[IO].tlsContext.insecureResource
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO].connect(serverSocket.address).flatMap(clientContext.client(_))
      } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

      Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }

          client.concurrently(echoServer)
        }
        .compile
        .to(Chunk)
        .assertEquals(msg)
    }

    test("blinding") {
      val msg = Chunk.array(("Hello, world! " * 20000).getBytes)

      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
        client = Network[IO].connect(serverSocket.address).flatMap(tlsContext.client(_))
      } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

      val echo = Stream
        .resource(setup)
        .flatMap { case (server, clientSocket) =>
          val echoServer = server.map { socket =>
            socket.reads.chunks.foreach(socket.write(_))
          }.parJoinUnbounded

          val client = Stream.resource(clientSocket).flatMap { clientSocket =>
            Stream.exec(clientSocket.write(msg)) ++
              clientSocket.reads.take(msg.size.toLong)
          }

          client.concurrently(echoServer)
        }
        .compile
        .drain

      val checkStarvation = IO.sleep(3.seconds).timed.flatMap { case (duration, _) =>
        IO(assert(clue(duration) < 4.seconds, "starved during blinding"))
      }

      val checkBlinding =
        echo.attempt.flatMap(result => IO(assert(clue(result).isLeft))).timed.flatMap {
          case (duration, _) => IO(assert(clue(duration) > 9.seconds, "didn't blind on error"))
        }

      checkStarvation.both(checkBlinding).void
    }
  }

  test("present application protocol") {
    val setup = for {
      tlsContext <- testTlsContext
      serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
      client = Network[IO]
        .connect(serverSocket.address)
        .flatMap(
          tlsContext
            .clientBuilder(_)
            .withParameters(
              TLSParameters(serverName = Some("Unknown"), protocolPreferences = Some(List("h2")))
            )
            .build
        )
    } yield serverSocket.accept.flatMap(s =>
      Stream.resource(
        tlsContext
          .serverBuilder(s)
          .withParameters(TLSParameters(protocolPreferences = Some(List("h2"))))
          .build
      )
    ) -> client

    Stream
      .resource(setup)
      .flatMap { case (server, clientSocket) =>
        val echoServer = server.map { socket =>
          socket.reads.chunks.foreach(socket.write(_))
        }.parJoinUnbounded

        val client = Stream.resource(clientSocket).evalMap { clientSocket =>
          clientSocket.applicationProtocol
        }

        client.concurrently(echoServer)
      }
      .compile
      .lastOrError
      .map(assertEquals(_, "h2"))
  }

  test("missing application protocol") {
    val setup = for {
      tlsContext <- testTlsContext
      serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
      client = Network[IO]
        .connect(serverSocket.address)
        .flatMap(
          tlsContext
            .clientBuilder(_)
            .withParameters(TLSParameters(serverName = Some("Unknown")))
            .build
        )
    } yield serverSocket.accept.flatMap(s => Stream.resource(tlsContext.server(s))) -> client

    Stream
      .resource(setup)
      .flatMap { case (server, clientSocket) =>
        val echoServer = server.map { socket =>
          socket.reads.chunks.foreach(socket.write(_))
        }.parJoinUnbounded

        val client = Stream.resource(clientSocket).evalMap { clientSocket =>
          clientSocket.applicationProtocol
        }

        client.concurrently(echoServer)
      }
      .compile
      .lastOrError
      .map(assertEquals(_, ""))
  }

  group("releasing the socket finishes") {
    // Releasing a TLS socket is uncancelable, so a hang is detected without waiting on it
    def finishes(use: IO[Unit]): IO[Unit] =
      use.start.flatMap(
        _.joinWithNever.timeoutTo(10.seconds, IO(fail("releasing the TLS socket never finished")))
      )

    type Write = (Socket[IO], Chunk[Byte]) => Stream[IO, Int]

    // Forwards to `socket`, but writes call `onWrite`
    def interceptWrites(socket: Socket[IO], onWrite: Write): Socket[IO] =
      new Socket[IO] {
        override def writeIncremental(bytes: Chunk[Byte]): Stream[IO, Int] =
          onWrite(socket, bytes)
        def write(bytes: Chunk[Byte]): IO[Unit] = writeIncremental(bytes).compile.drain
        def writes: Pipe[IO, Byte, Nothing] = _.chunks.foreach(write)
        def read(maxBytes: Int): IO[Option[Chunk[Byte]]] = socket.read(maxBytes)
        def readN(numBytes: Int): IO[Chunk[Byte]] = socket.readN(numBytes)
        def reads: Stream[IO, Byte] = socket.reads
        def endOfInput: IO[Unit] = socket.endOfInput
        def endOfOutput: IO[Unit] = socket.endOfOutput
        def address: GenSocketAddress = socket.address
        def peerAddress: GenSocketAddress = socket.peerAddress
        def supportedOptions: IO[Set[SocketOption.Key[?]]] = socket.supportedOptions
        def getOption[A](key: SocketOption.Key[A]): IO[Option[A]] = socket.getOption(key)
        def setOption[A](key: SocketOption.Key[A], value: A): IO[Unit] =
          socket.setOption(key, value)
        @deprecated("No replacement; sockets are open until they are finalized", "3.13.0")
        def isOpen: IO[Boolean] = socket.isOpen
        @deprecated("Use address instead", "3.13.0")
        def localAddress: IO[SocketAddress[IpAddress]] = socket.localAddress
        @deprecated("Use peerAddress instead", "3.13.0")
        def remoteAddress: IO[SocketAddress[IpAddress]] = socket.remoteAddress
      }

    val msg = Chunk.array("Hello, world!".getBytes)

    // Connects a client whose underlying socket writes with `write`, and returns what `use`
    // returns and what the server read
    def connect[A](write: Write)(
        use: TLSSocket[IO] => IO[A]
    ): IO[(A, Either[Throwable, Chunk[Byte]])] = {
      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
      } yield (tlsContext, serverSocket)

      setup.use { case (tlsContext, serverSocket) =>
        val server = serverSocket.accept.head
          .flatMap(s => Stream.resource(tlsContext.server(s)).flatMap(_.reads))
          .compile
          .to(Chunk)
          .attempt

        val client = Network[IO]
          .connect(serverSocket.address)
          .flatMap { socket =>
            tlsContext
              .clientBuilder(interceptWrites(socket, write))
              .withParameters(TLSParameters(serverName = Some("Unknown")))
              .build
          }
          .use(use)

        server.start.flatMap { serverFiber =>
          IO.ref(Option.empty[A]).flatMap { result =>
            finishes(client.flatMap(a => result.set(Some(a)))) >>
              (result.get.map(_.get), serverFiber.joinWithNever).tupled
          }
        }
      }
    }

    test("after the socket fails a write, which fails later writes") {
      IO.ref(false).flatMap { failWrites =>
        val write: Write = (socket, bytes) =>
          Stream.eval(failWrites.get).flatMap { fail =>
            if (fail) Stream.raiseError[IO](new IOException("write failed"))
            else socket.writeIncremental(bytes)
          }
        connect(write) { tlsSocket =>
          failWrites.set(true) >> tlsSocket.write(msg).attempt.flatMap { first =>
            failWrites.set(false) >> tlsSocket.write(msg).attempt.tupleLeft(first)
          }
        }.map { case ((first, second), _) =>
          assert(first.isLeft, "the write succeeded")
          // s2n counts the failed record as sent, so the stream is corrupt from there on
          assert(second.isLeft, "a write after the failed one succeeded")
        }
      }
    }

    type BlockedWrite = (Socket[IO], Chunk[Byte], IO[Unit]) => Stream[IO, Int]

    // Writes `msg` on a fiber, with the socket write of its record replaced by `blockedWrite`,
    // which runs the given effect to block. Once it is blocked, this runs `onBlocked` with the
    // writing fiber, then lets the socket write finish soon after, even if `onBlocked` failed,
    // while the TLS socket is released. Checks that the server gets `msg` exactly, and returns
    // the writing fiber.
    def blockWrite(
        blockedWrite: BlockedWrite
    )(onBlocked: FiberIO[Unit] => IO[Unit]): IO[FiberIO[Unit]] =
      (IO.ref(false), IO.deferred[Unit], IO.deferred[Unit]).flatMapN {
        (blockNextWrite, blocked, resume) =>
          val write: Write = (socket, bytes) =>
            Stream.eval(blockNextWrite.getAndSet(false)).flatMap { block =>
              if (block) blockedWrite(socket, bytes, blocked.complete(()) >> resume.get)
              else socket.writeIncremental(bytes)
            }
          connect(write) { tlsSocket =>
            blockNextWrite.set(true) >> tlsSocket.write(msg).start.flatTap { writer =>
              (blocked.get >> onBlocked(writer))
                .guarantee((IO.sleep(100.millis) >> resume.complete(())).start.void)
            }
          }.map { case (writer, received) =>
            assertEquals(received, Right(msg))
            writer
          }
      }

    // Cancels the writing fiber, which must not wait for the blocked socket write
    def cancelPromptly(writer: FiberIO[Unit]): IO[Unit] =
      writer.cancel.start.flatMap(
        _.joinWithNever.timeoutTo(1.second, IO(fail("canceling the write waited for the socket")))
      )

    // Blocks once the socket has written `written(record)` of the record, before the rest
    def blockPartway(written: Chunk[Byte] => Chunk[Byte]): BlockedWrite =
      (socket, bytes, block) =>
        socket.writeIncremental(written(bytes)) ++ Stream.exec(block) ++
          socket.writeIncremental(bytes.drop(written(bytes).size))

    test("after a write is canceled before reaching the socket, which still sends it") {
      blockWrite(blockPartway(_ => Chunk.empty))(cancelPromptly).void
    }

    test("after a write is canceled partway, which still sends the rest") {
      blockWrite(blockPartway(record => record.take(record.size / 2)))(cancelPromptly).void
    }

    test("after a write is canceled once the socket has sent it, which does not send it again") {
      // The socket wrote the whole record, but was canceled before reporting it
      val sentThenBlocked: BlockedWrite = (socket, bytes, block) =>
        Stream.exec(socket.write(bytes)) ++ Stream.exec(block) ++ Stream.emit(bytes.size)
      blockWrite(sentThenBlocked)(cancelPromptly).void
    }

    test("while another fiber is writing, which finishes its write") {
      blockWrite(blockPartway(record => record.take(record.size / 2)))(_ => IO.unit)
        .flatMap(_.joinWithNever.timeout(10.seconds))
    }

    test("while another fiber writes many records, which finishes its write") {
      // Many records, so the release overlaps s2n encrypting them
      val data = Chunk.array(Array.tabulate[Byte](1 << 20)(i => (i % 251).toByte))
      (1 to 10).toList.traverse_ { i =>
        connect((socket, bytes) => socket.writeIncremental(bytes)) { tlsSocket =>
          tlsSocket.write(data).start <* IO.sleep((i * 2).millis)
        }.flatMap { case (writer, received) =>
          assertEquals(received.map(_.size), Right(data.size))
          assertEquals(received, Right(data))
          writer.joinWithNever.timeout(10.seconds)
        }
      }
    }

    test("after the handshake is canceled, which cancels its socket write") {
      (IO.deferred[Unit], IO.deferred[Unit]).flatMapN { (blocked, canceled) =>
        val write: Write = (_, _) =>
          Stream.exec(blocked.complete(()) >> IO.never[Unit].onCancel(canceled.complete(()).void))
        val setup = for {
          tlsContext <- testTlsContext
          serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
          socket <- Network[IO].connect(serverSocket.address)
        } yield (tlsContext, socket)
        setup.use { case (tlsContext, socket) =>
          tlsContext
            .clientBuilder(interceptWrites(socket, write))
            .withParameters(TLSParameters(serverName = Some("Unknown")))
            .build
            .use_
            .start
            .flatMap { client =>
              blocked.get >> finishes(client.cancel) >>
                canceled.get.timeoutTo(1.second, IO(fail("the socket write was not canceled")))
            }
        }
      }
    }

    // Like `connect`, but also gives `use` a function that starts a TLS write with its next
    // socket write blocked, and returns the writing fiber, once blocked, and an effect that lets
    // the socket write finish
    def connectBlocking[A](
        use: (TLSSocket[IO], IO[Unit] => IO[(FiberIO[Unit], IO[Unit])]) => IO[A]
    ): IO[(A, Either[Throwable, Chunk[Byte]])] =
      IO.ref(Option.empty[(Deferred[IO, Unit], Deferred[IO, Unit])]).flatMap { blockNextWrite =>
        val write: Write = (socket, bytes) =>
          Stream.eval(blockNextWrite.getAndSet(None)).flatMap {
            case Some((blocked, resume)) =>
              Stream.exec(blocked.complete(()) >> resume.get) ++ socket.writeIncremental(bytes)
            case None => socket.writeIncremental(bytes)
          }
        def block(tlsWrite: IO[Unit]): IO[(FiberIO[Unit], IO[Unit])] =
          (IO.deferred[Unit], IO.deferred[Unit]).flatMapN { (blocked, resume) =>
            blockNextWrite.set(Some((blocked, resume))) >>
              tlsWrite.start.flatMap(writer => blocked.get.as((writer, resume.complete(()).void)))
          }
        connect(write)(use(_, block))
      }

    // Larger than a TLS record, and than the 64 KiB that a write encrypts at once
    val bigMsg = Chunk.array(Array.tabulate[Byte](200000)(i => (i % 251).toByte))
    val firstSlice = bigMsg.take(64 * 1024)

    // After a send stops partway, s2n requires a retry with the rest of the same data, and would
    // otherwise skip that much of the next write's data. Writes never leave it stopped partway.

    test("after a large write is canceled, which still allows other writes") {
      connectBlocking { (tlsSocket, block) =>
        block(tlsSocket.write(bigMsg)).flatMap { case (writer, resume) =>
          cancelPromptly(writer) >> resume >> tlsSocket.write(bigMsg) >> tlsSocket.write(msg)
        }
      }.map { case (_, received) =>
        // The canceled write's first slice was already encrypted, so it is sent whole
        assertEquals(received, Right(firstSlice ++ bigMsg ++ msg))
      }
    }

    test("after a write waiting behind another is canceled, which still allows other writes") {
      connectBlocking { (tlsSocket, block) =>
        block(tlsSocket.write(msg)).flatMap { case (first, resume) =>
          tlsSocket.write(msg).start.flatMap { second =>
            IO.sleep(100.millis) >> cancelPromptly(second)
          } >> cancelPromptly(first) >> resume >> tlsSocket.write(bigMsg)
        }
      }.map { case (_, received) => assertEquals(received, Right(msg ++ bigMsg)) }
    }

    test("after an incremental write is abandoned, which still allows other writes") {
      connect((socket, bytes) => socket.writeIncremental(bytes)) { tlsSocket =>
        tlsSocket.writeIncremental(bigMsg).take(1).compile.toList.flatTap { _ =>
          tlsSocket.write(msg)
        }
      }.map { case (wrote, received) =>
        assertEquals(wrote, List(firstSlice.size))
        assertEquals(received, Right(firstSlice ++ msg))
      }
    }

    test("after a write is canceled, which still sends what it encrypted without waiting") {
      // Cancels writes at random moments. After each, nothing should arrive once the TLS socket
      // is idle, until an empty write, which sends only what the send buffer still holds.
      val setup = for {
        tlsContext <- testTlsContext
        serverSocket <- Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
      } yield (tlsContext, serverSocket)
      setup.use { case (tlsContext, serverSocket) =>
        IO.ref(0L).flatMap { received =>
          val server = serverSocket.accept.head
            .flatMap(s => Stream.resource(tlsContext.server(s)))
            .flatMap(_.reads.chunks)
            .foreach(c => received.update(_ + c.size))
            .compile
            .drain
          val receivedOnceIdle = IO.sleep(100.millis) >> received.get
          val rounds = Network[IO]
            .connect(serverSocket.address)
            .flatMap { socket =>
              tlsContext
                .clientBuilder(socket)
                .withParameters(TLSParameters(serverName = Some("Unknown")))
                .build
            }
            .use { tlsSocket =>
              (1 to 40).toList.traverse { round =>
                tlsSocket.write(bigMsg).start.flatMap { writer =>
                  IO.sleep((round % 4).millis) >> writer.cancel
                } >> receivedOnceIdle.flatMap { before =>
                  tlsSocket.write(Chunk.empty) >> receivedOnceIdle.map(_ - before)
                }
              }
            }
          server.background.surround(rounds).map { stranded =>
            assertEquals(stranded.filter(_ > 0), Nil, "bytes sent only by a later write")
          }
        }
      }
    }

    // On a plain socket, TLS writes encrypted bytes straight from its send buffer, recording
    // exactly what the socket accepted, rather than on a fiber per write as with the sockets above.
    // These tests make the socket stop accepting bytes with a peer that stops reading.
    group("with a peer that stops reading") {
      // Small socket buffers, so that a write blocks soon
      val bufferSize = 16 * 1024
      // Much larger than the socket buffers
      val hugeMsg = Chunk.array(Array.tabulate[Byte](8 << 20)(i => (i % 251).toByte))
      val slice = 64 * 1024

      // Connects a client to a server that doesn't read until `startReading`. Gives `use` the
      // client, its underlying socket, `startReading`, and an effect that waits until the server
      // has read `n` bytes. Returns what `use` returns and what the server read in total.
      def connectToStalledPeer[A](
          use: (TLSSocket[IO], Socket[IO], IO[Unit], Int => IO[Unit]) => IO[A]
      ): IO[(A, Either[Throwable, Chunk[Byte]])] = {
        val setup = for {
          tlsContext <- testTlsContext
          serverSocket <- Network[IO].bind(
            SocketAddress(ip"127.0.0.1", Port.Wildcard),
            List(SocketOption.receiveBufferSize(bufferSize))
          )
        } yield (tlsContext, serverSocket)

        setup.use { case (tlsContext, serverSocket) =>
          (IO.deferred[Unit], IO.ref(Chunk.empty[Byte])).flatMapN { (reading, received) =>
            val server = serverSocket.accept.head
              .flatMap(s => Stream.resource(tlsContext.server(s)))
              .evalTap(_ => reading.get)
              .flatMap(_.reads.chunks)
              .foreach(chunk => received.update(_ ++ chunk))
              .compile
              .drain
              .attempt

            val awaitReceived: Int => IO[Unit] = n =>
              (IO.sleep(10.millis) >> received.get.map(_.size))
                .iterateUntil(_ >= n)
                .void
                .timeoutTo(10.seconds, IO(fail(s"the server never received $n bytes")))

            val client = Network[IO]
              .connect(serverSocket.address, List(SocketOption.sendBufferSize(bufferSize)))
              .flatMap { socket =>
                tlsContext
                  .clientBuilder(socket)
                  .withParameters(TLSParameters(serverName = Some("Unknown")))
                  .build
                  .tupleRight(socket)
              }
              .use { case (tlsSocket, socket) =>
                use(tlsSocket, socket, reading.complete(()).void, awaitReceived)
              }

            server.start.flatMap { serverFiber =>
              IO.ref(Option.empty[A]).flatMap { result =>
                finishes(client.flatMap(a => result.set(Some(a)))) >>
                  (result.get.map(_.get), serverFiber.joinWithNever).tupled
                    .flatMap { case (a, outcome) => received.get.map(r => (a, outcome.as(r))) }
              }
            }
          }
        }
      }

      // Starts writing `hugeMsg`, and returns the writing fiber once the socket has stopped
      // accepting bytes, with how many bytes of `hugeMsg` were encrypted by then
      def writeUntilBlocked(tlsSocket: TLSSocket[IO]): IO[(FiberIO[Unit], Int)] =
        IO.ref(0).flatMap { written =>
          tlsSocket
            .writeIncremental(hugeMsg)
            .foreach(n => written.update(_ + n))
            .compile
            .drain
            .start
            .flatMap { writer =>
              // Each slice is encrypted, then written to the socket, then counted, so a write
              // that stopped making progress is blocked writing the slice after those counted
              def awaitBlocked(before: Int): IO[Int] =
                IO.sleep(250.millis) >> written.get.flatMap { now =>
                  if (now == before) IO.pure(now) else awaitBlocked(now)
                }
              awaitBlocked(-1).flatMap { counted =>
                IO(assert(counted < hugeMsg.size, "the write never blocked"))
                  .as((writer, Math.min(counted + slice, hugeMsg.size)))
              }
            }
        }

      test("after a blocked write is canceled, which still sends what it encrypted") {
        connectToStalledPeer { (tlsSocket, _, startReading, awaitReceived) =>
          writeUntilBlocked(tlsSocket).flatMap { case (writer, encrypted) =>
            // Without another write, which would send what was left in the send buffer anyway
            cancelPromptly(writer) >> startReading >> awaitReceived(encrypted) >>
              tlsSocket.write(msg).as(encrypted)
          }
        }.map { case (encrypted, received) =>
          assertEquals(received, Right(hugeMsg.take(encrypted) ++ msg))
        }
      }

      test("after a blocked write is canceled, which later writes wait for") {
        connectToStalledPeer { (tlsSocket, _, startReading, _) =>
          writeUntilBlocked(tlsSocket).flatMap { case (writer, encrypted) =>
            cancelPromptly(writer) >> tlsSocket.write(bigMsg).start.flatMap { next =>
              IO.sleep(100.millis) >> startReading >> next.joinWithNever.timeout(10.seconds)
            } >> tlsSocket.write(msg).as(encrypted)
          }
        }.map { case (encrypted, received) =>
          assertEquals(received, Right(hugeMsg.take(encrypted) ++ bigMsg ++ msg))
        }
      }

      test("right after a blocked write is canceled, which still sends what it encrypted") {
        connectToStalledPeer { (tlsSocket, _, startReading, _) =>
          writeUntilBlocked(tlsSocket).flatMap { case (writer, encrypted) =>
            // Releasing waits for the canceled write's bytes, until the server reads them
            cancelPromptly(writer) >>
              (IO.sleep(100.millis) >> startReading).start.as(encrypted)
          }
        }.map { case (encrypted, received) =>
          // Ends cleanly, as releasing sends close_notify after them
          assertEquals(received, Right(hugeMsg.take(encrypted)))
        }
      }

      test("after the socket fails a blocked write, which fails later writes") {
        connectToStalledPeer { (tlsSocket, socket, startReading, _) =>
          writeUntilBlocked(tlsSocket).flatMap { case (writer, _) =>
            socket.endOfOutput >> startReading >>
              writer.join.timeout(10.seconds).flatMap { outcome =>
                tlsSocket.write(msg).attempt.tupleLeft(outcome)
              }
          }
        }.map { case ((outcome, next), _) =>
          val failure = outcome match {
            case Outcome.Errored(e) => e
            case _                  => fail(s"the blocked write was not failed: $outcome")
          }
          // Raises the same error without trying the socket again, as the stream is corrupt
          assert(next.left.exists(_ eq failure), s"a later write got $next, not $failure")
        }
      }

      test("on a socket that TLS writes to directly, which these tests rely on") {
        Network[IO]
          .bind(SocketAddress(ip"127.0.0.1", Port.Wildcard))
          .flatMap(serverSocket => Network[IO].connect(serverSocket.address))
          .use { socket =>
            IO {
              assert(S2nConnection.exactSocket(socket).isDefined)
              val wrapped = interceptWrites(socket, (s, bytes) => s.writeIncremental(bytes))
              assert(S2nConnection.exactSocket(wrapped).isEmpty)
            }
          }
      }
    }
  }
}
