/*
 * Copyright 2015 Heiko Seeberger
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.github.pjfanning.pekkohttpcirce

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.marshalling.Marshal
import org.apache.pekko.http.scaladsl.model.ContentTypes.{ `application/json`, `text/plain(UTF-8)` }
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.unmarshalling.Unmarshaller.UnsupportedContentTypeException
import org.apache.pekko.http.scaladsl.unmarshalling.{ Unmarshal, Unmarshaller }
import org.apache.pekko.util.ByteString
import com.github.pjfanning.pekkohttpcircebase.ErrorAccumulatingSupport
import cats.data.{ NonEmptyList, ValidatedNel }
import cats.implicits.toShow
import io.circe.CursorOp.DownField
import io.circe.{ DecodingFailure, ParsingFailure, Printer }
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.scalatest.{ BeforeAndAfterAll, EitherValues }

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

object CirceSupportSpec {

  final case class Foo(bar: String) {
    require(bar startsWith "bar", "bar must start with 'bar'!")
  }

  final case class MultiFoo(a: String, b: String)

  final case class OptionFoo(a: Option[String])
}

final class CirceSupportSpec
    extends AsyncWordSpec
    with Matchers
    with BeforeAndAfterAll
    with ScalaFutures
    with EitherValues {
  import CirceSupportSpec._

  private implicit val system: ActorSystem = ActorSystem()

  // a ByteString made of several arrays, split inside multi-byte characters
  private def fragment(bytes: ByteString): ByteString =
    bytes
      .grouped(3)
      .map(group => ByteString.fromArrayUnsafe(group.toArray))
      .foldLeft(ByteString.empty)(_ ++ _)

  // a ByteString that is a slice of a larger array
  private def slice(bytes: ByteString): ByteString =
    (ByteString("xx") ++ bytes ++ ByteString("yy")).compact.drop(2).dropRight(2)

  private val `application/json-home` =
    MediaType.applicationWithFixedCharset("json-home", HttpCharsets.`UTF-8`, "json-home")

  /**
    * Specs common to both [[FailFastCirceSupport]] and [[ErrorAccumulatingCirceSupport]]
    */
  private def commonCirceSupport(support: BaseCirceSupport): Unit = {
    import io.circe.generic.auto._
    import support._

    "enable marshalling and unmarshalling objects for generic derivation" in {
      val foo = Foo("bar")
      Marshal(foo)
        .to[RequestEntity]
        .flatMap(Unmarshal(_).to[Foo])
        .map(_ shouldBe foo)
    }

    "provide proper error messages for requirement errors" in {
      val entity = HttpEntity(`application/json`, """{ "bar": "baz" }""")
      Unmarshal(entity)
        .to[Foo]
        .failed
        .map(_ should have message "requirement failed: bar must start with 'bar'!")
    }

    "fail with NoContentException when unmarshalling empty entities" in {
      val entity = HttpEntity.empty(`application/json`)
      Unmarshal(entity)
        .to[Foo]
        .failed
        .map(_ shouldBe Unmarshaller.NoContentException)
    }

    "fail with UnsupportedContentTypeException when Content-Type is not `application/json`" in {
      val entity = HttpEntity("""{ "bar": "bar" }""")
      Unmarshal(entity)
        .to[Foo]
        .failed
        .map(
          _ shouldBe UnsupportedContentTypeException(Some(`text/plain(UTF-8)`), `application/json`)
        )
    }

    "write None as null by default" in {
      val optionFoo = OptionFoo(None)
      Marshal(optionFoo)
        .to[RequestEntity]
        .map(_.asInstanceOf[HttpEntity.Strict].data.decodeString("UTF-8") shouldBe "{\"a\":null}")
    }

    "not write None" in {
      implicit val printer: Printer = Printer.noSpaces.copy(dropNullValues = true)
      val optionFoo                 = OptionFoo(None)
      Marshal(optionFoo)
        .to[RequestEntity]
        .map(_.asInstanceOf[HttpEntity.Strict].data.decodeString("UTF-8") shouldBe "{}")
    }
  }

  "FailFastCirceSupport" should {
    import FailFastCirceSupport._
    import io.circe.generic.auto._

    behave like commonCirceSupport(FailFastCirceSupport)

    "unmarshal multi-byte characters with safeUnmarshaller" in {
      val foo  = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val json = ByteString(s"""{"bar":"${foo.bar}"}""")
      for {
        foo1 <- Unmarshal(HttpEntity(`application/json`, json)).to[Either[io.circe.Error, Foo]]
        foo2 <- Unmarshal(HttpEntity(`application/json`, fragment(json)))
          .to[Either[io.circe.Error, Foo]]
        foo3 <- Unmarshal(HttpEntity(`application/json`, slice(json)))
          .to[Either[io.circe.Error, Foo]]
      } yield {
        foo1 shouldBe Right(foo)
        foo2 shouldBe Right(foo)
        foo3 shouldBe Right(foo)
      }
    }

    "honour a non UTF-8 charset with safeUnmarshaller" in {
      val utf16Json = MediaType.customWithFixedCharset("application", "json", HttpCharsets.`UTF-16`)
      object Utf16Support extends FailFastCirceSupport {
        override def unmarshallerContentTypes: List[ContentTypeRange] = List(utf16Json)
      }
      val foo    = Foo("bar-\u00e9\u4e2d")
      val entity =
        HttpEntity(utf16Json, ByteString(s"""{"bar":"${foo.bar}"}""".getBytes("UTF-16")))
      Unmarshal(entity)
        .to[Either[io.circe.Error, Foo]](Utf16Support.safeUnmarshaller[Foo], implicitly, implicitly)
        .map(_ shouldBe Right(foo))
    }

    "return a ParsingFailure for invalid json with safeUnmarshaller" in {
      val entity = HttpEntity(`application/json`, fragment(ByteString("""{"bar":"bar" """)))
      Unmarshal(entity)
        .to[Either[io.circe.Error, Foo]]
        .map(_.left.value shouldBe a[ParsingFailure])
    }

    "fail with a ParsingFailure when unmarshalling empty entities with safeUnmarshaller" in {
      val entity = HttpEntity.empty(`application/json`)
      Unmarshal(entity)
        .to[Either[io.circe.Error, Foo]]
        .futureValue
        .left
        .value shouldBe a[ParsingFailure]
    }

    "fail-fast and return only the first unmarshalling error" in {
      val entity = HttpEntity(`application/json`, """{ "a": 1, "b": 2 }""")
      val error  =
        DecodingFailure("Got value '1' with wrong type, expecting string", List(DownField("a")))
      Unmarshal(entity)
        .to[MultiFoo]
        .failed
        .map(_.getMessage shouldBe error.getMessage())
    }

    "fail-fast and return only the first unmarshalling error with safeUnmarshaller" in {
      val entity                = HttpEntity(`application/json`, """{ "a": 1, "b": 2 }""")
      val error: io.circe.Error =
        DecodingFailure("Got value '1' with wrong type, expecting string", List(DownField("a")))
      Unmarshal(entity)
        .to[Either[io.circe.Error, MultiFoo]]
        .futureValue
        .left
        .value
        .getMessage shouldBe error.getMessage
    }

    "allow unmarshalling with passed in Content-Types" in {
      val foo = Foo("bar")

      object CustomCirceSupport extends FailFastCirceSupport {
        override def unmarshallerContentTypes: List[ContentTypeRange] =
          List(`application/json`, `application/json-home`)
      }
      import CustomCirceSupport._

      val entity = HttpEntity(`application/json`, """{ "bar": "bar" }""")
      Unmarshal(entity).to[Foo].map(_ shouldBe foo)
    }
  }

  "ErrorAccumulatingCirceSupport" should {
    import ErrorAccumulatingCirceSupport._
    import io.circe.generic.auto._

    behave like commonCirceSupport(ErrorAccumulatingCirceSupport)

    "fail with a NonEmptyList of Errors when unmarshalling empty entities with safeUnmarshaller" in {
      val entity = HttpEntity.empty(`application/json`)
      Unmarshal(entity)
        .to[ValidatedNel[io.circe.Error, Foo]]
        .futureValue
        .toEither
        .left
        .value shouldBe a[NonEmptyList[_]]
    }

    "accumulate and return all unmarshalling errors" in {
      val entity = HttpEntity(`application/json`, """{ "a": 1, "b": 2 }""")
      val errors =
        NonEmptyList.of(
          DecodingFailure("Got value '1' with wrong type, expecting string", List(DownField("a"))),
          DecodingFailure("Got value '2' with wrong type, expecting string", List(DownField("b")))
        )
      val errorMessage = ErrorAccumulatingSupport.DecodingFailures(errors).getMessage
      Unmarshal(entity)
        .to[MultiFoo]
        .failed
        .map(_.getMessage shouldBe errorMessage)
    }

    "accumulate and return all unmarshalling errors with safeUnmarshaller" in {
      val entity = HttpEntity(`application/json`, """{ "a": 1, "b": 2 }""")
      val errors: NonEmptyList[DecodingFailure] =
        NonEmptyList.of(
          DecodingFailure("Got value '1' with wrong type, expecting string", List(DownField("a"))),
          DecodingFailure("Got value '2' with wrong type, expecting string", List(DownField("b")))
        )
      val errorMessage   = ErrorAccumulatingSupport.DecodingFailures(errors).getMessage
      val result: String = Unmarshal(entity)
        .to[ValidatedNel[io.circe.Error, MultiFoo]]
        .futureValue
        .toEither
        .left
        .value
        .collect { case df: DecodingFailure =>
          df.show
        }
        .mkString("\n")

      errorMessage shouldBe result
    }

    "allow unmarshalling with passed in Content-Types" in {
      val foo = Foo("bar")

      object CustomCirceSupport extends ErrorAccumulatingCirceSupport {
        override def unmarshallerContentTypes: List[ContentTypeRange] =
          List(`application/json`, `application/json-home`)
      }
      import CustomCirceSupport._

      val entity = HttpEntity(`application/json-home`, """{ "bar": "bar" }""")
      Unmarshal(entity).to[Foo].map(_ shouldBe foo)
    }
  }

  override protected def afterAll(): Unit = {
    Await.ready(system.terminate(), 42.seconds)
    super.afterAll()
  }
}
