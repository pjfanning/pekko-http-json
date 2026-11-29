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

package com.github.pjfanning.pekkohttpupickle

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.marshalling.Marshal
import org.apache.pekko.http.scaladsl.model.ContentTypes.{ `application/json`, `text/plain(UTF-8)` }
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.unmarshalling.Unmarshaller.UnsupportedContentTypeException
import org.apache.pekko.http.scaladsl.unmarshalling.{ Unmarshal, Unmarshaller }
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import upickle.default.{ ReadWriter, macroRW }
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

object UpickleSupportSpec {

  object Foo {
    implicit val rw: ReadWriter[Foo] = macroRW
  }

  final case class Foo(bar: String) {
    require(bar startsWith "bar", "bar must start with 'bar'!")
  }
}

final class UpickleSupportSpec extends AsyncWordSpec with Matchers with BeforeAndAfterAll {
  import UpickleSupport._
  import UpickleSupportSpec._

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

  "UpickleSupport" should {
    "enable marshalling and unmarshalling of case classes" in {
      val foo = Foo("bar")
      Marshal(foo)
        .to[RequestEntity]
        .flatMap(Unmarshal(_).to[Foo])
        .map(_ shouldBe foo)
    }

    "enable streamed marshalling and unmarshalling for json arrays" in {
      val foos = (0 to 100).map(i => Foo(s"bar-$i")).toList

      Marshal(Source(foos))
        .to[RequestEntity]
        .flatMap(entity => Unmarshal(entity).to[SourceOf[Foo]])
        .flatMap(_.runWith(Sink.seq))
        .map(_ shouldBe foos)
    }

    "unmarshal entities whose bytes are not backed by exactly one array" in {
      val foo        = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val json       = ByteString(upickle.default.write(foo))
      val fragmented = fragment(json)
      val sliced     = slice(json)
      fragmented.isCompact shouldBe false
      sliced.isCompact shouldBe false
      for {
        foo1 <- Unmarshal(HttpEntity(`application/json`, fragmented)).to[Foo]
        foo2 <- Unmarshal(HttpEntity(`application/json`, sliced)).to[Foo]
      } yield {
        foo1 shouldBe foo
        foo2 shouldBe foo
      }
    }

    "unmarshal ByteStrings that are not backed by exactly one array" in {
      val foo  = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val json = ByteString(upickle.default.write(foo))
      for {
        foo1 <- Unmarshal(json).to[Foo]
        foo2 <- Unmarshal(fragment(json)).to[Foo]
        foo3 <- Unmarshal(slice(json)).to[Foo]
      } yield {
        foo1 shouldBe foo
        foo2 shouldBe foo
        foo3 shouldBe foo
      }
    }

    "unmarshal entities with a charset other than UTF-8" in {
      val utf16Json = MediaType.customWithFixedCharset("application", "json", HttpCharsets.`UTF-16`)
      object Utf16Support extends UpickleSupport {
        override def mediaTypes: scala.collection.immutable.Seq[MediaType.WithFixedCharset] =
          List(utf16Json)
      }
      val foo    = Foo("bar-\u00e9\u4e2d")
      val entity = HttpEntity(utf16Json, ByteString(upickle.default.write(foo).getBytes("UTF-16")))
      Unmarshal(entity)
        .to[Foo](Utf16Support.unmarshaller[Foo], implicitly, implicitly)
        .map(_ shouldBe foo)
    }

    "provide proper error messages for requirement errors" in {
      val entity = HttpEntity(MediaTypes.`application/json`, """{ "bar": "baz" }""")
      Unmarshal(entity)
        .to[Foo]
        .failed
        // upickle wraps reader exceptions in a TraceException that reports the JSON path
        .map(_.getCause should have message "requirement failed: bar must start with 'bar'!")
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

    "allow unmarshalling with passed in Content-Types" in {
      val foo                     = Foo("bar")
      val `application/json-home` =
        MediaType.applicationWithFixedCharset("json-home", HttpCharsets.`UTF-8`, "json-home")

      object CustomUpickleSupport extends UpickleSupport {
        override def unmarshallerContentTypes = List(`application/json`, `application/json-home`)
      }
      import CustomUpickleSupport._

      val entity = HttpEntity(`application/json-home`, """{ "bar": "bar" }""")
      Unmarshal(entity).to[Foo].map(_ shouldBe foo)
    }
  }

  override protected def afterAll() = {
    Await.ready(system.terminate(), 42.seconds)
    super.afterAll()
  }
}
