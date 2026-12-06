package zga.client

import io.grpc.Metadata
import io.grpc.Status
import zga.error.Error
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object UnaryClientCallListenerTest extends ZIOSpecDefault {

  private val trailerKey = Metadata.Key.of("test-trailer", Metadata.ASCII_STRING_MARSHALLER)

  override val spec = suite("UnaryClientCallListener")(
    test("returns the response message on a normal unary call") {
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed {
          listener.onHeaders(new Metadata)
          listener.onMessage("response")
          listener.onClose(Status.OK, new Metadata)
        }
        response <- listener.result
      } yield {
        assertTrue(response == "response") &&
        assertTrue(listener.isDone)
      }
    },
    test("wakes a waiting consumer when the response arrives asynchronously") {
      for {
        listener <- UnaryClientCallListener.make[String]
        fiber <- listener.result.fork
        _ <- fiber.status.repeatUntil(_.isSuspended)
        _ <- ZIO.succeed {
          listener.onHeaders(new Metadata)
          listener.onMessage("response")
          listener.onClose(Status.OK, new Metadata)
        }
        response <- fiber.join
      } yield {
        assertTrue(response == "response") &&
        assertTrue(listener.isDone)
      }
    },
    test("fails when onClose succeeds without a message") {
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed {
          listener.onHeaders(new Metadata)
          listener.onClose(Status.OK, new Metadata)
        }
        exit <- listener.result.exit
      } yield {
        assertErrorIs[Error.Internal](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).flatMap(_.description).contains("No data received"))
      }
    },
    test("preserves trailers when onClose fails with a defect") {
      val trailers = new Metadata
      trailers.put(trailerKey, "value")
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed(listener.onClose(null, trailers))
        exit <- listener.result.exit
      } yield {
        assertErrorIs[Error.Internal](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).map(_.trailers.get(trailerKey)).contains("value"))
      }
    },
    test("preserves the status when onClose receives null trailers") {
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed(listener.onClose(Status.PERMISSION_DENIED.withDescription("denied"), null))
        exit <- listener.result.exit
      } yield {
        assertErrorIs[Error.PermissionDenied](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).flatMap(_.description).contains("denied")) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).exists(_.trailers != null))
      }
    },
    test("fails on a second response without waiting for the call to close") {
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed {
          listener.onHeaders(new Metadata)
          listener.onMessage("first")
          listener.onMessage("second")
        }
        exit <- listener.result.exit
      } yield {
        assertErrorIs[Error.Internal](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).flatMap(_.description).contains("onMessage called more than once for unary call"))
      }
    },
    test("a protocol error takes precedence over the status the call closes with") {
      for {
        listener <- UnaryClientCallListener.make[String]
        _ <- ZIO.succeed {
          listener.onHeaders(new Metadata)
          listener.onMessage("first")
          listener.onMessage("second")
          listener.onClose(Status.CANCELLED, new Metadata)
        }
        exit <- listener.result.exit
      } yield {
        assertErrorIs[Error.Internal](exit)
      }
    },
  ) @@ TestAspect.timeout(15.seconds)
}
