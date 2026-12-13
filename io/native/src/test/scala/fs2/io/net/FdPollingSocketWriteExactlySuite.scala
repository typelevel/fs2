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

import scala.concurrent.duration._

import cats.effect.IO
import cats.effect.kernel.Outcome
import cats.syntax.all._
import com.comcast.ip4s._

class FdPollingSocketWriteExactlySuite extends Fs2Suite {

  // A buffer whose read position writeExactly advances as the socket takes its bytes
  private final class Out(val array: Array[Byte]) extends FdPollingSocket.Outgoing {
    var position = 0
    def offset: Int = position
    def length: Int = array.length - position
    def advance(written: Int): Unit = position += written
  }

  // Writes `data` with writeExactly on small socket buffers, canceling it at random, sometimes
  // more than once, and resuming from the same buffer each time. The peer must receive `data`
  // exactly: a send not recorded in the same step would be sent again after a cancel.
  def round(rnd: scala.util.Random, slowPeer: Boolean): IO[Unit] = {
    val data = new Array[Byte](256 * 1024 + rnd.nextInt(256 * 1024))
    rnd.nextBytes(data)
    val small = List(SocketOption.receiveBufferSize(8192))
    Network[IO].bind(SocketAddress(ip"127.0.0.1", Port.Wildcard), small).use { serverSocket =>
      val server = serverSocket.accept.head
        .flatMap(_.reads.chunks.evalTap(_ => IO.sleep(200.micros).whenA(slowPeer)))
        .compile
        .fold(Chunk.empty[Byte])(_ ++ _)
      server.start.flatMap { serverFiber =>
        Network[IO]
          .connect(serverSocket.address, List(SocketOption.sendBufferSize(8192)))
          .use { socket =>
            val fd = socket match {
              case fd: FdPollingSocket[IO @unchecked] => fd
              case other => fail(s"expected an FdPollingSocket, got $other")
            }
            val out = new Out(data)
            def cancel(writer: cats.effect.FiberIO[Unit]): IO[Unit] =
              rnd.nextInt(3) match {
                case 0 => writer.cancel
                case 1 => (writer.cancel, writer.cancel).parTupled.void
                case _ => writer.cancel >> IO.sleep(50.micros) >> writer.cancel
              }
            def loop: IO[Unit] =
              IO.unlessA(out.length == 0) {
                fd.writeExactly(out).start.flatMap { writer =>
                  IO.sleep(rnd.nextInt(1000).micros) >> cancel(writer) >> writer.join.flatMap {
                    case Outcome.Errored(e) => IO.raiseError(e)
                    case _                  => loop
                  }
                }
              }
            loop >> socket.endOfOutput
          }
          .flatMap(_ => serverFiber.joinWithNever.timeout(30.seconds))
          .map { received =>
            assertEquals(received.size, data.length)
            assert(received.toArray.sameElements(data), "received bytes differ from those written")
          }
      }
    }
  }

  test("writeExactly sends every byte exactly once, however often it is canceled") {
    val rnd = new scala.util.Random(3808)
    (1 to 20).toList.traverse_(i => round(rnd, slowPeer = i % 2 == 0))
  }
}
