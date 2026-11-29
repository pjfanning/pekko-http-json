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

package com.github.pjfanning.pekkohttpjackson

import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.util.JsonRecyclerPools.BoundedPool
import com.fasterxml.jackson.databind.json.JsonMapper
import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.marshalling.Marshal
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.model.ContentTypes.{ `application/json`, `text/plain(UTF-8)` }
import org.apache.pekko.http.scaladsl.unmarshalling.{ Unmarshal, Unmarshaller }
import org.apache.pekko.http.scaladsl.unmarshalling.Unmarshaller.UnsupportedContentTypeException
import org.apache.pekko.stream.scaladsl.{ Sink, Source }
import org.apache.pekko.util.ByteString
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import scala.concurrent.{ Await, Future, Promise }
import scala.concurrent.duration.DurationInt

object JacksonSupportSpec {

  final case class Foo(bar: String) {
    require(bar startsWith "bar", "bar must start with 'bar'!")
  }
}

final class JacksonSupportSpec extends AsyncWordSpec with Matchers with BeforeAndAfterAll {
  import JacksonSupport._
  import JacksonSupportSpec._

  private implicit val system: ActorSystem = ActorSystem()

  // scala.jdk.FutureConverters is not available for Scala 2.12
  private def toScala[A](stage: java.util.concurrent.CompletionStage[A]): Future[A] = {
    val promise = Promise[A]()
    stage.whenComplete { (value: A, error: Throwable) =>
      if (error == null) promise.success(value) else promise.failure(error)
      ()
    }
    promise.future
  }

  private def toJsonBytes(foo: Foo): ByteString =
    ByteString.fromArrayUnsafe(defaultObjectMapper.writeValueAsBytes(foo))

  // a ByteString made of several arrays, split inside multi-byte characters
  private def fragment(bytes: ByteString): ByteString =
    bytes
      .grouped(3)
      .map(group => ByteString.fromArrayUnsafe(group.toArray))
      .foldLeft(ByteString.empty)(_ ++ _)

  // a ByteString that is a slice of a larger array
  private def slice(bytes: ByteString): ByteString =
    (ByteString("xx") ++ bytes ++ ByteString("yy")).compact.drop(2).dropRight(2)

  "JacksonSupport" should {
    "should enable marshalling and unmarshalling of case classes" in {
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

    "should enable marshalling and unmarshalling of arrays of values" in {
      val foo = Seq(Foo("bar"))
      Marshal(foo)
        .to[RequestEntity]
        .flatMap(Unmarshal(_).to[Seq[Foo]])
        .map(_ shouldBe foo)
    }

    "unmarshal entities whose bytes are not backed by exactly one array" in {
      val foo        = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val fragmented = fragment(toJsonBytes(foo))
      val sliced     = slice(toJsonBytes(foo))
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

    "unmarshal entities with a charset other than UTF-8" in {
      val utf16Json = MediaType.customWithFixedCharset("application", "json", HttpCharsets.`UTF-16`)
      object Utf16Support extends JacksonSupport {
        override def mediaTypes: scala.collection.immutable.Seq[MediaType.WithFixedCharset] =
          List(utf16Json)
      }
      val foo    = Foo("bar-\u00e9\u4e2d")
      val json   = defaultObjectMapper.writeValueAsString(foo)
      val entity = HttpEntity(utf16Json, ByteString(json.getBytes("UTF-16")))
      Unmarshal(entity)
        .to[Foo](Utf16Support.unmarshaller[Foo], implicitly, implicitly)
        .map(_ shouldBe foo)
    }

    "unmarshal entities with the Java API" in {
      val foo          = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val unmarshaller = Jackson.unmarshaller(defaultObjectMapper, classOf[Foo])
      val ec           = system.dispatcher
      for {
        foo1 <- toScala(
          unmarshaller.unmarshal(HttpEntity(`application/json`, toJsonBytes(foo)), ec, system)
        )
        foo2 <- toScala(
          unmarshaller.unmarshal(
            HttpEntity(`application/json`, fragment(toJsonBytes(foo))),
            ec,
            system
          )
        )
        foo3 <- toScala(
          unmarshaller.unmarshal(
            HttpEntity(`application/json`, slice(toJsonBytes(foo))),
            ec,
            system
          )
        )
      } yield {
        foo1 shouldBe foo
        foo2 shouldBe foo
        foo3 shouldBe foo
      }
    }

    "unmarshal ByteStrings with the Java API" in {
      val foo          = Foo("bar-\u00e9\u4e2d\ud83d\ude00")
      val unmarshaller = Jackson.byteStringUnmarshaller(defaultObjectMapper, classOf[Foo])
      val ec           = system.dispatcher
      for {
        foo1 <- toScala(unmarshaller.unmarshal(toJsonBytes(foo), ec, system))
        foo2 <- toScala(unmarshaller.unmarshal(fragment(toJsonBytes(foo)), ec, system))
        foo3 <- toScala(unmarshaller.unmarshal(slice(toJsonBytes(foo)), ec, system))
      } yield {
        foo1 shouldBe foo
        foo2 shouldBe foo
        foo3 shouldBe foo
      }
    }

    "fail with JacksonUnmarshallingException for invalid json with the Java API" in {
      val unmarshaller = Jackson.byteStringUnmarshaller(defaultObjectMapper, classOf[Foo])
      toScala(
        unmarshaller.unmarshal(fragment(ByteString("""{"bar":"bar" """)), system.dispatcher, system)
      ).failed
        .map(_ shouldBe a[Jackson.JacksonUnmarshallingException])
    }

    "provide proper error messages for requirement errors" in {
      val entity = HttpEntity(MediaTypes.`application/json`, """{ "bar": "baz" }""")
      Unmarshal(entity)
        .to[Foo]
        .failed
        .map(_.getMessage should include("requirement failed: bar must start with 'bar'!"))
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

      object CustomJacksonSupport extends JacksonSupport {
        override def unmarshallerContentTypes = List(`application/json`, `application/json-home`)
      }
      import CustomJacksonSupport._

      val entity = HttpEntity(`application/json-home`, """{ "bar": "bar" }""")
      Unmarshal(entity).to[Foo].map(_ shouldBe foo)
    }

    "default the stream read constraints" in {
      val defaultFactory = JacksonSupport.createJsonFactory(JacksonSupport.jacksonConfig)
      val src            = defaultFactory.streamReadConstraints()
      src.getMaxNestingDepth shouldEqual 1000
      src.getMaxNumberLength shouldEqual 1000
      src.getMaxStringLength shouldEqual 20000000
      src.getMaxNameLength shouldEqual 50000
      src.getMaxDocumentLength shouldEqual -1
    }

    "default the stream write constraints" in {
      val defaultFactory = JacksonSupport.createJsonFactory(JacksonSupport.jacksonConfig)
      val swc            = defaultFactory.streamWriteConstraints()
      swc.getMaxNestingDepth shouldEqual 1000
    }

    "default the buffer recycler" in {
      val defaultFactory = JacksonSupport.createJsonFactory(JacksonSupport.jacksonConfig)
      val pool           = defaultFactory._getRecyclerPool()
      pool.getClass.getSimpleName shouldEqual "ThreadLocalPool"
    }

    "support config override for the buffer recycler" in {
      val testCfg = ConfigFactory
        .parseString("""buffer-recycler.pool-instance=bounded
                       |buffer-recycler.bounded-pool-size=1234""".stripMargin)
        .withFallback(JacksonSupport.jacksonConfig)
      val factory = JacksonSupport.createJsonFactory(testCfg)
      val pool    = factory._getRecyclerPool()
      pool.getClass.getSimpleName shouldEqual "BoundedPool"
      pool.asInstanceOf[BoundedPool].capacity() shouldEqual 1234
    }

    "respect pekko-http-json.jackson.read.feature.include-source-in-location" in {
      val defaultFactory = JacksonSupport.createJsonFactory(JacksonSupport.jacksonConfig)
      defaultFactory.isEnabled(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION) shouldBe false
      val testCfg = ConfigFactory
        .parseString("read.feature.include-source-in-location=true")
        .withFallback(JacksonSupport.jacksonConfig)
      val testFactory = JacksonSupport.createJsonFactory(testCfg)
      testFactory.isEnabled(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION) shouldBe true
      JsonMapper
        .builder(testFactory)
        .build()
        .isEnabled(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION) shouldBe true
    }

    "support loading jackson-module-parameter-names" in {
      val testCfg = ConfigFactory
        .parseString(
          """jackson-modules += "com.fasterxml.jackson.module.paramnames.ParameterNamesModule""""
        )
        .withFallback(JacksonSupport.jacksonConfig)
        .resolve()
      val mapper = JacksonSupport.createObjectMapper(testCfg)
      mapper.getRegisteredModuleIds should contain("jackson-module-parameter-names")
      mapper.getRegisteredModuleIds should contain(
        "com.fasterxml.jackson.module.scala.DefaultScalaModule"
      )
    }
  }

  override protected def afterAll() = {
    Await.ready(system.terminate(), 42.seconds)
    super.afterAll()
  }
}
