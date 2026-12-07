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
package file

import cats.effect.{IO, Resource}
import cats.effect.std.CountDownLatch
import cats.syntax.all._
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.{FileChannel, FileLock, ReadableByteChannel, WritableByteChannel}
import java.nio.file.{Files => JFiles, StandardOpenOption}
import java.util.concurrent.atomic.AtomicInteger

class JvmFilesSuite extends Fs2Suite with BaseFileSuite {

  /** Delegating `FileChannel` that counts positional and sequential writes, and can be
    * made to fail every write.
    */
  private final class RecordingFileChannel(underlying: FileChannel, failWrites: Boolean)
      extends FileChannel {
    val positionalWrites = new AtomicInteger(0)
    val sequentialWrites = new AtomicInteger(0)

    private def failIfRequested(): Unit =
      if (failWrites) throw new IOException("injected write failure")

    override def write(src: ByteBuffer): Int = {
      sequentialWrites.incrementAndGet()
      failIfRequested()
      underlying.write(src)
    }
    override def write(src: ByteBuffer, position: Long): Int = {
      positionalWrites.incrementAndGet()
      failIfRequested()
      underlying.write(src, position)
    }
    override def write(srcs: Array[ByteBuffer], offset: Int, length: Int): Long = {
      sequentialWrites.incrementAndGet()
      failIfRequested()
      underlying.write(srcs, offset, length)
    }
    override def read(dst: ByteBuffer): Int = underlying.read(dst)
    override def read(dsts: Array[ByteBuffer], offset: Int, length: Int): Long =
      underlying.read(dsts, offset, length)
    override def read(dst: ByteBuffer, position: Long): Int = underlying.read(dst, position)
    override def position(): Long = underlying.position()
    override def position(newPosition: Long): FileChannel = {
      underlying.position(newPosition); this
    }
    override def size(): Long = underlying.size()
    override def truncate(size: Long): FileChannel = { underlying.truncate(size); this }
    override def force(metaData: Boolean): Unit = underlying.force(metaData)
    override def transferTo(position: Long, count: Long, target: WritableByteChannel): Long =
      underlying.transferTo(position, count, target)
    override def transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long =
      underlying.transferFrom(src, position, count)
    override def map(mode: FileChannel.MapMode, position: Long, size: Long): MappedByteBuffer =
      underlying.map(mode, position, size)
    override def lock(position: Long, size: Long, shared: Boolean): FileLock =
      underlying.lock(position, size, shared)
    override def tryLock(position: Long, size: Long, shared: Boolean): FileLock =
      underlying.tryLock(position, size, shared)
    override protected def implCloseChannel(): Unit = underlying.close()
  }

  private def openNioAppend(path: Path): FileChannel =
    FileChannel.open(
      path.toNioPath,
      StandardOpenOption.CREATE,
      StandardOpenOption.WRITE,
      StandardOpenOption.APPEND
    )

  private def utf8(s: String): Chunk[Byte] = Chunk.array(s.getBytes("UTF-8"))

  group("append mode") {
    test("Files.open records append mode only for Flag.Append") {
      def appendModeOf(path: Path, flags: Flags): IO[Boolean] =
        Files[IO].open(path, flags).use {
          case h: SyncFileHandle[IO] => IO.pure(h.appendMode)
          case other                 => IO.raiseError(new AssertionError(s"unexpected $other"))
        }
      tempFile.use { path =>
        (
          appendModeOf(path, Flags.Append),
          appendModeOf(path, Flags.Write),
          appendModeOf(path, Flags(Flag.Write)),
          appendModeOf(path, Flags.Read)
        ).tupled.assertEquals((true, false, false, false))
      }
    }

    // Deterministic on every OS: detects the positional-append design even where the
    // kernel/libc would silently append anyway (e.g. Linux with glibc).
    test("write cursor on an append-mode handle never issues positional writes") {
      tempFile.use { path =>
        IO(new RecordingFileChannel(openNioAppend(path), failWrites = false)).flatMap { ch =>
          val handle = FileHandle.make[IO](ch, appendMode = true)
          // three chunks -> three cursor writes
          val in = Stream(utf8("a"), utf8("bc"), utf8("def")).covary[IO].flatMap(Stream.chunk(_))
          WriteCursor(handle, 0L)
            .writeAll(in)
            .void
            .stream
            .compile
            .drain
            .guarantee(IO(ch.close())) >>
            IO {
              assertEquals(ch.positionalWrites.get, 0)
              assertEquals(ch.sequentialWrites.get, 3)
            } >>
            Files[IO].readUtf8(path).compile.string.assertEquals("abcdef")
        }
      }
    }

    test("explicit FileHandle.write stays positional on an append-mode handle") {
      tempFile.use { path =>
        IO(new RecordingFileChannel(openNioAppend(path), failWrites = false)).flatMap { ch =>
          val handle = FileHandle.make[IO](ch, appendMode = true)
          // Only the call path is asserted: whether a positional write on an O_APPEND
          // descriptor succeeds is platform dependent (e.g. EOPNOTSUPP with musl >= 1.2.6
          // on Linux < 6.9), and this change deliberately leaves it as is.
          handle.write(utf8("x"), 0L).attempt.guarantee(IO(ch.close())) >>
            IO {
              assertEquals(ch.positionalWrites.get, 1)
              assertEquals(ch.sequentialWrites.get, 0)
            }
        }
      }
    }

    test("write cursor on a non-append handle keeps positional writes") {
      tempFile.use { path =>
        IO(
          new RecordingFileChannel(
            FileChannel.open(path.toNioPath, StandardOpenOption.WRITE),
            failWrites = false
          )
        ).flatMap { ch =>
          val handle = FileHandle.make[IO](ch, appendMode = false)
          WriteCursor(handle, 2L).write(utf8("zz")).guarantee(IO(ch.close())) >>
            IO {
              assertEquals(ch.positionalWrites.get, 1)
              assertEquals(ch.sequentialWrites.get, 0)
            }
        }
      }
    }

    // JVM only: on Scala.js, FileHandle.write currently ignores the offset on recent
    // Node versions (a separate, pre-existing issue), so this cannot live in FilesSuite yet.
    test("explicit positional writes on a non-append handle overwrite at the offset") {
      def readString(p: Path) = Files[IO].readUtf8(p).compile.string
      tempFile.use { path =>
        Stream.chunk(utf8("0123456789")).through(Files[IO].writeAll(path)).compile.drain >>
          Files[IO]
            .open(path, Flags(Flag.Write))
            .use(_.write(utf8("ab"), 3L))
            .assertEquals(2) >>
          readString(path).assertEquals("012ab56789") >>
          Files[IO]
            .writeCursor(path, Flags(Flag.Write))
            .use(_.seek(7L).write(utf8("XY")).map(_.offset))
            .assertEquals(9L) >>
          readString(path).assertEquals("012ab56XY9")
      }
    }

    test("concurrent independent appenders do not overwrite each other") {
      val recordsPerWriter = 200
      def records(tag: String): List[String] =
        (0 until recordsPerWriter).toList.map(i => f"$tag-$i%04d\n")
      val recsA = records("writer-A")
      val recsB = records("writer-B")

      def writer(path: Path, latch: CountDownLatch[IO], recs: List[String]): IO[Unit] =
        // writeAll opens the file (capturing the current size as the cursor offset)
        // before pulling the input, so both writers have opened the file before
        // either one writes. Each record is a separate chunk, hence a separate write.
        (Stream.exec(latch.release >> latch.await) ++
          Stream.emits(recs).covary[IO].flatMap(r => Stream.chunk(utf8(r))))
          .through(Files[IO].writeAll(path, Flags.Append))
          .compile
          .drain

      tempFile.use { path =>
        Stream.chunk(utf8("base\n")).through(Files[IO].writeAll(path)).compile.drain >>
          CountDownLatch[IO](2).flatMap { latch =>
            (writer(path, latch, recsA), writer(path, latch, recsB)).parTupled
          } >>
          Files[IO].readUtf8(path).compile.string.map { actual =>
            assert(actual.startsWith("base\n"), actual.take(100))
            val lines = actual.linesIterator.toList.drop(1)
            // No ordering between the writers is required, only that nothing is lost,
            // overwritten or duplicated.
            assertEquals(lines.sorted, (recsA ++ recsB).map(_.dropRight(1)).sorted)
            assertEquals(actual.length, "base\n".length + (recsA ++ recsB).map(_.length).sum)
          }
      }
    }

    test("append cursor appends after data written by others since it was opened") {
      tempFile.use { path =>
        Stream.chunk(utf8("base\n")).through(Files[IO].writeAll(path)).compile.drain >>
          Files[IO].writeCursor(path, Flags.Append).use { cursor =>
            // another writer appends after the cursor captured its offset
            IO(
              JFiles.write(path.toNioPath, "other\n".getBytes("UTF-8"), StandardOpenOption.APPEND)
            ) >>
              cursor.write(utf8("mine\n"))
          } >>
          Files[IO].readUtf8(path).compile.string.assertEquals("base\nother\nmine\n")
      }
    }

    test("native write errors on the append path propagate once and the channel is closed") {
      tempFile.use { path =>
        IO(new RecordingFileChannel(openNioAppend(path), failWrites = true)).flatMap { ch =>
          // Same resource shape as Files.open: acquire channel, close on release.
          val handle =
            Resource.make(IO.pure(ch))(c => IO(c.close())).map(FileHandle.make[IO](_, true))
          Stream
            .resource(handle)
            .flatMap(h => WriteCursor(h, 0L).writeAll(Stream.chunk(utf8("data"))).void.stream)
            .compile
            .drain
            .intercept[IOException]
            .map(e => assertEquals(e.getMessage, "injected write failure")) >>
            IO {
              assertEquals(ch.sequentialWrites.get, 1) // attempted once, never retried
              assertEquals(ch.positionalWrites.get, 0)
              assert(!ch.isOpen)
            }
        }
      }
    }
  }
  group("support non-default filesystems") {
    import com.google.common.jimfs.{Configuration, Jimfs}

    test("copy from local filesystem to in-memory filesystem") {
      val fs = Jimfs.newFileSystem(Configuration.unix)
      tempFile.evalMap(modify).use { src =>
        val dst = Path.fromFsPath(fs, "copied")
        Files[IO].copy(src, dst) *> (Files[IO].size(src), Files[IO].size(dst)).tupled.map {
          case (srcSize, dstSize) => assertEquals(dstSize, srcSize)
        }
      }
    }
  }

  test("traversal order in walk is compatible with NIO") {
    tempFilesHierarchy.use { dir =>
      val nioWalk = IO {
        val paths = JFiles
          .walk(dir.toNioPath)
          .iterator
        var out: List[Path] = Nil
        while (paths.hasNext) {
          val path = paths.next
          out = out :+ Path.fromNioPath(path)
        }
        out
      }

      val walk = Files[IO].walk(dir).compile.toList

      (walk, nioWalk).mapN(assertEquals(_, _))
    }
  }

  test("read from SeekableByteChannel") {
    Stream
      .resource(
        tempFile
          .evalMap(modify)
          .flatMap(path =>
            Files[IO].openSeekableByteChannel(
              IO.blocking(JFiles.newByteChannel(path.toNioPath, Flag.Read.option)),
              new UnsupportedOperationException()
            )
          )
          .map(new ReadCursor[IO](_, 0))
      )
      .flatMap(_.readAll(4096).void.stream)
      .compile
      .toList
      .assertEquals(List[Byte](0, 1, 2, 3))
  }

}
