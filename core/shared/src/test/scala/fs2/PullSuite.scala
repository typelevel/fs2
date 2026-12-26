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

import cats.effect.IO
import cats.effect.kernel.Ref
import org.scalacheck.Prop.forAll
import scala.concurrent.duration._
import cats.effect.testkit.TestControl

class PullSuite extends Fs2Suite {
  test("early termination of uncons") {
    Ref.of[IO, Int](0).flatMap { ref =>
      Stream(1, 2, 3)
        .onFinalize(ref.update(_ + 1))
        .pull
        .echoChunk
        .void
        .stream
        .compile
        .drain >> ref.get.assertEquals(1)
    }
  }

  property("fromEither") {
    forAll { (either: Either[Throwable, Int]) =>
      val pull: Pull[Fallible, Int, Unit] = Pull.fromEither[Fallible](either)

      either match {
        case Left(l)  => assertEquals(pull.stream.compile.toList, Left(l))
        case Right(r) =>
          assertEquals(pull.stream.compile.toList, Right(List(r)))
      }
    }
  }

  property("loop") {
    forAll { (list: List[Int]) =>
      def customOutput(s: List[Int]): Pull[Pure, Int, Option[List[Int]]] =
        s match {
          case head :: tail => Pull.output1(head).as(Some(tail))
          case Nil          => Pull.pure(None)
        }

      val result = Pull.loop(customOutput)(list).stream.compile.toList

      assertEquals(result, list)
    }
  }

  test("loop is stack safe") {
    val stackUnsafeSize = if (isJVM) 1000000 else 10000
    def func(s: Int): Pull[Pure, Nothing, Option[Int]] =
      s match {
        case `stackUnsafeSize` => Pull.pure(None)
        case _                 => Pull.pure(Some(s + 1))
      }

    Pull.loop(func)(0).stream.compile.drain
  }

  property("loopEither") {
    forAll { (list: List[Int], rightValue: String) =>
      def customOutputReturnsString(s: List[Int]): Pull[Pure, Int, Either[List[Int], String]] =
        s match {
          case head :: tail => Pull.output1(head).as(Left(tail))
          case Nil          => Pull.pure(Right(rightValue))
        }

      val result =
        Pull
          .loopEither(customOutputReturnsString)(list)
          .map(v => assert(v == rightValue))
          .void
          .stream

      result.assertEmits(list)
    }
  }

  test("loopEither is stack safe") {
    val stackUnsafeSize = if (isJVM) 1000000 else 10000
    def func(s: Int): Pull[Pure, Nothing, Either[Int, Unit]] =
      s match {
        case `stackUnsafeSize` => Pull.pure(Right(()))
        case _                 => Pull.pure(Left(s + 1))
      }

    Pull.loopEither(func)(0).stream.compile.drain
  }

  group("sleep") {
    test("sleep for a finite duration") {
      TestControl
        .executeEmbed(
          IO.monotonic.flatMap { start =>
            Pull.sleep[IO](1.second).stream.compile.drain >> IO.monotonic.map(_ - start)
          }
        )
        .assertEquals(1.seconds)
    }

    test("sleep for an infinite duration does not terminate") {
      val prog = Pull.sleep[IO](Duration.Inf).stream.compile.drain

      TestControl.executeEmbed(prog).intercept[TestControl.NonTerminationException]
    }
  }
}
