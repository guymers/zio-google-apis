package zga.client

import io.grpc.Metadata
import io.grpc.Status
import zga.error.Error
import zio.Chunk
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

object StreamingClientCallListenerTest extends ZIOSpecDefault {

  private val trailerKey = Metadata.Key.of("test-trailer", Metadata.ASCII_STRING_MARSHALLER)

  override val spec = suite("StreamingClientCallListener")(
    test("ignores callbacks after its stream is shut down") {
      for {
        listener <- StreamingClientCallListener.make[String]
        _ <- ZIO.succeed(listener.onMessage("first"))
        // ending the stream early shuts its queue down
        _ <- listener.stream.take(1).runDrain
        exit <- ZIO.attempt {
          listener.onMessage("late")
          listener.onClose(Status.OK, new Metadata)
        }.exit
      } yield {
        assertTrue(exit.isSuccess)
      }
    },
    test("preserves trailers when onClose fails with a defect") {
      val trailers = new Metadata
      trailers.put(trailerKey, "value")
      for {
        listener <- StreamingClientCallListener.make[String]
        _ <- ZIO.succeed(listener.onClose(null, trailers))
        exit <- listener.stream.runDrain.exit
      } yield {
        assertErrorIs[Error.Internal](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).map(_.trailers.get(trailerKey)).contains("value"))
      }
    },
    test("wakes a waiting consumer across threads and preserves message order") {
      val expected = (1 to 100).map(i => s"msg-$i").toList
      for {
        listener <- StreamingClientCallListener.make[String]
        fiber <- listener.stream.runCollect.fork
        _ <- ZIO.foreachDiscard(expected)(msg => ZIO.succeed(listener.onMessage(msg)) *> ZIO.yieldNow)
        _ <- ZIO.succeed(listener.onClose(Status.OK, new Metadata))
        actual <- fiber.join
      } yield {
        assertTrue(actual == Chunk.fromIterable(expected)) &&
        assertTrue(listener.isClosed)
      }
    },
  ) @@ TestAspect.timeout(15.seconds)
}
