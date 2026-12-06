package zga.client

import io.grpc.Metadata
import io.grpc.Status
import zga.error.Error
import zio.Chunk
import zio.Promise
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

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
        assertTrue(exit.causeOption.flatMap(_.failureOption).map(_.trailers.get(trailerKey)) == Some("value"))
      }
    },
    test("preserves the status when onClose receives null trailers") {
      for {
        listener <- StreamingClientCallListener.make[String]
        _ <- ZIO.succeed(listener.onClose(Status.PERMISSION_DENIED.withDescription("denied"), null))
        exit <- listener.stream.runDrain.exit
      } yield {
        assertErrorIs[Error.PermissionDenied](exit) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).flatMap(_.description).contains("denied")) &&
        assertTrue(exit.causeOption.flatMap(_.failureOption).exists(_.trailers != null))
      }
    },
    test("wakes a waiting consumer across threads and preserves message order") {
      val expected = (1 to 100).map(i => s"msg-$i").toList
      val consumerThread = new AtomicReference[Thread]()
      val producerThread = new AtomicReference[Thread]()
      val sendClose = new CountDownLatch(1)
      for {
        listener <- StreamingClientCallListener.make[String]
        receivedAll <- Promise.make[Nothing, Unit]
        fiber <- listener.stream
          .tap { msg =>
            ZIO.succeed(consumerThread.set(Thread.currentThread())) *>
              ZIO.whenDiscard(msg == expected.last)(receivedAll.succeed(()).unit)
          }
          .runCollect
          .fork
        // wait until the consumer is parked in `takeBatch` before offering
        _ <- fiber.status.repeatUntil(_.isSuspended)
        producer = new Thread(
          () => {
            producerThread.set(Thread.currentThread())
            expected.foreach(listener.onMessage)
            sendClose.await()
            listener.onClose(Status.OK, new Metadata)
          },
          "test-grpc-transport",
        )
        _ <- ZIO.succeed {
          producer.setDaemon(true)
          producer.start()
        }
        _ <- receivedAll.await
        // wait until the consumer parks again after draining all messages before closing
        _ <- fiber.status.repeatUntil(_.isSuspended)
        _ <- ZIO.succeed(sendClose.countDown())
        actual <- fiber.join
        _ <- ZIO.attemptBlocking(producer.join())
      } yield {
        assertTrue(actual == Chunk.fromIterable(expected)) &&
        assertTrue(listener.isClosed) &&
        assertTrue(producerThread.get() ne consumerThread.get())
      }
    },
  ) @@ TestAspect.timeout(15.seconds)
}
