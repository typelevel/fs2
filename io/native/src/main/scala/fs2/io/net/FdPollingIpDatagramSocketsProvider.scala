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

import com.comcast.ip4s._
import cats.effect.LiftIO
import cats.effect.kernel.Async
import cats.effect.kernel.Resource
import cats.syntax.all._
import fs2.io.internal.SocketHelpers
import fs2.io.internal.syssocket.{bind => sbind}

import scala.scalanative.posix.sys.socket.{bind => _, connect => _, accept => _, _}
import fs2.io.internal.NativeUtil.guard_
import java.net.StandardSocketOptions
import scala.scalanative.meta.LinktimeInfo

private final class FdPollingIpDatagramSocketsProvider[F[_]: Dns: LiftIO](implicit F: Async[F])
    extends IpDatagramSocketsProvider[F] {

  // On BSD and macOS, SO_REUSEADDR alone does not let two UDP sockets share a port: that needs
  // SO_REUSEPORT as well. The JDK sets both for datagram sockets (`NET_SetSockOpt` in
  // `net_util_md.c`), so do the same to behave like the JVM.
  private def setDatagramOption(fd: Int, so: SocketOption): F[Unit] =
    SocketHelpers.setOption(fd, so.key, so.value) *> {
      if (so.key == StandardSocketOptions.SO_REUSEADDR && isBsd)
        SocketHelpers.setOption(
          fd,
          StandardSocketOptions.SO_REUSEPORT,
          so.value.asInstanceOf[java.lang.Boolean]
        )
      else F.unit
    }

  private def isBsd: Boolean = LinktimeInfo.isMac || LinktimeInfo.isFreeBSD

  override def bindDatagramSocket(
      address: SocketAddress[Host],
      options: List[SocketOption]
  ): Resource[F, DatagramSocket[F]] = for {
    poller <- Resource.eval(fileDescriptorPoller[F])
    resolvedHost <- Resource.eval(address.host.resolve)
    ipv4 = resolvedHost.isInstanceOf[Ipv4Address]
    fd <- SocketHelpers.openNonBlocking(if (ipv4) AF_INET else AF_INET6, SOCK_DGRAM)
    _ <- Resource.eval(options.traverse_(setDatagramOption(fd, _)))
    handle <- poller.registerFileDescriptor(fd, true, true).mapK(LiftIO.liftK)
    _ <- Resource.eval {
      F.delay {
        val resolvedAddress = SocketAddress(resolvedHost, address.port)
        SocketHelpers.toSockaddr(resolvedAddress) { (addr, len) =>
          guard_(sbind(fd, addr, len))
        }
      }

    }
    datagram <- FdPollingDatagramSocket(
      fd,
      handle,
      SocketHelpers.getAddress(fd, if (ipv4) AF_INET else AF_INET6)
    )
  } yield datagram
}
