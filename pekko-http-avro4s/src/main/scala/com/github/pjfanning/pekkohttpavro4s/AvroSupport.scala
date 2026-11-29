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

package com.github.pjfanning.pekkohttpavro4s

import org.apache.pekko.http.javadsl.common.JsonEntityStreamingSupport
import org.apache.pekko.http.scaladsl.common.EntityStreamingSupport
import org.apache.pekko.http.scaladsl.marshalling.{ Marshaller, Marshalling, ToEntityMarshaller }
import org.apache.pekko.http.scaladsl.model._
import org.apache.pekko.http.scaladsl.model.MediaTypes.`application/json`
import org.apache.pekko.http.scaladsl.unmarshalling.{ FromEntityUnmarshaller, Unmarshaller }
import org.apache.pekko.http.scaladsl.util.FastFuture
import org.apache.pekko.stream.scaladsl.{ Flow, Source }
import org.apache.pekko.util.ByteString
import com.sksamuel.avro4s.{
  AvroInputStream,
  AvroOutputStream,
  AvroSchema,
  Decoder,
  Encoder,
  SchemaFor
}

import java.io.ByteArrayOutputStream
import scala.collection.immutable.Seq
import scala.concurrent.Future
import scala.util.control.NonFatal

/**
  * Automatic to and from JSON marshalling/unmarshalling using *avro4s* protocol.
  */
object AvroSupport extends AvroSupport

/**
  * Automatic to and from JSON marshalling/unmarshalling using *avro4s* protocol.
  */
trait AvroSupport {
  type SourceOf[A] = Source[A, _]

  private val defaultMediaTypes: Seq[MediaType.WithFixedCharset] = List(`application/json`)
  private val defaultContentTypes: Seq[ContentTypeRange]         =
    defaultMediaTypes.map(ContentTypeRange.apply)
  // built on byteStringUnmarshaller because Unmarshaller.byteArrayUnmarshaller always copies the
  // entity bytes into a new array, which the stream based decoder has no use for
  // a def rather than a val: a new private val in a trait adds abstract accessors that classes
  // compiled against an earlier 3.x release would not implement
  private def byteStringUnmarshaller: FromEntityUnmarshaller[ByteString] =
    Unmarshaller.byteStringUnmarshaller.forContentTypes(unmarshallerContentTypes: _*)

  private def sourceByteStringMarshaller(
      mediaType: MediaType.WithFixedCharset
  ): Marshaller[SourceOf[ByteString], MessageEntity] =
    Marshaller[SourceOf[ByteString], MessageEntity] { implicit ec => value =>
      try
        FastFuture.successful {
          Marshalling.WithFixedContentType(
            mediaType,
            () => HttpEntity(contentType = mediaType, data = value)
          ) :: Nil
        }
      catch {
        case NonFatal(e) => FastFuture.failed(e)
      }
    }

  private val jsonSourceStringMarshaller =
    Marshaller.oneOf(mediaTypes: _*)(sourceByteStringMarshaller)

  private def jsonSource[A: SchemaFor: Encoder](entitySource: SourceOf[A])(implicit
      support: JsonEntityStreamingSupport
  ): SourceOf[ByteString] =
    entitySource
      // toByteArray returns a fresh array, so it can be wrapped without copying
      .map { obj =>
        val baos   = new ByteArrayOutputStream()
        val stream = AvroOutputStream.json[A].to(baos).build()
        stream.write(obj)
        stream.close()
        ByteString.fromArrayUnsafe(baos.toByteArray)
      }
      .via(support.framingRenderer)

  def unmarshallerContentTypes: Seq[ContentTypeRange] = defaultContentTypes

  def mediaTypes: Seq[MediaType.WithFixedCharset] = defaultMediaTypes

  /**
    * `ByteString` => `A`
    *
    * @tparam A
    *   type to decode
    * @return
    *   unmarshaller for any `A` value
    */
  implicit def fromByteStringUnmarshaller[A: SchemaFor: Decoder]: Unmarshaller[ByteString, A] = {
    // building the schema is expensive, so it is done once rather than per value decoded
    val schema = AvroSchema[A]
    Unmarshaller { ec => bs =>
      Future {
        if (bs.isEmpty) throw Unmarshaller.NoContentException
        val in = AvroInputStream.json[A].from(bs.asInputStream).build(schema)
        try in.iterator.next()
        finally in.close()
      }(ec)
    }
  }

  /**
    * HTTP entity => `A`
    */
  implicit def unmarshaller[A: SchemaFor: Decoder]: FromEntityUnmarshaller[A] = {
    val schema = AvroSchema[A]
    byteStringUnmarshaller.map { bs =>
      if (bs.isEmpty) throw Unmarshaller.NoContentException
      val in = AvroInputStream.json[A].from(bs.asInputStream).build(schema)
      try in.iterator.next()
      finally in.close()
    }
  }

  /**
    * `A` => HTTP entity
    */
  implicit def marshaller[A: SchemaFor: Encoder]: ToEntityMarshaller[A] = {
    val mediaType   = mediaTypes.head
    val contentType = ContentType.WithFixedCharset(mediaType)
    Marshaller.withFixedContentType(contentType) { obj =>
      HttpEntity.Strict(
        contentType,
        ByteString.fromArrayUnsafe {
          val baos   = new ByteArrayOutputStream()
          val stream = AvroOutputStream.json[A].to(baos).build()
          stream.write(obj)
          stream.close()
          baos.toByteArray
        }
      )
    }
  }

  /**
    * HTTP entity => `Source[A, _]`
    *
    * @tparam A
    *   type to decode
    * @return
    *   unmarshaller for `Source[A, _]`
    */
  implicit def sourceUnmarshaller[A: SchemaFor: Decoder](implicit
      support: JsonEntityStreamingSupport = EntityStreamingSupport.json()
  ): FromEntityUnmarshaller[SourceOf[A]] =
    Unmarshaller
      .withMaterializer[HttpEntity, SourceOf[A]] { implicit ec => implicit mat => entity =>
        // resolved once per unmarshalling operation rather than once per stream element
        val elementUnmarshaller = implicitly[Unmarshaller[ByteString, A]]

        def asyncParse(bs: ByteString) =
          elementUnmarshaller(bs)

        def ordered =
          Flow[ByteString].mapAsync(support.parallelism)(asyncParse)

        def unordered =
          Flow[ByteString].mapAsyncUnordered(support.parallelism)(asyncParse)

        Future.successful {
          entity.dataBytes
            .via(support.framingDecoder)
            .via(if (support.unordered) unordered else ordered)
        }
      }
      .forContentTypes(unmarshallerContentTypes: _*)

  /**
    * `SourceOf[A]` => HTTP entity
    *
    * @tparam A
    *   type to encode
    * @return
    *   marshaller for any `SourceOf[A]` value
    */
  implicit def sourceMarshaller[A: SchemaFor: Encoder](implicit
      support: JsonEntityStreamingSupport = EntityStreamingSupport.json()
  ): ToEntityMarshaller[SourceOf[A]] =
    jsonSourceStringMarshaller.compose(jsonSource[A])
}
