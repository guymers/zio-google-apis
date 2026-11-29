package zga.client

import io.grpc.CallOptions
import io.grpc.ManagedChannel
import io.grpc.MethodDescriptor
import zio.ZIO
import zio.durationInt
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object ZChannelTest extends ZIOSpecDefault {

  override val spec = suite("ZChannel")(
    suite("shutdown")(
      test("interrupts awaitTermination and forces shutdownNow when interrupted") {
        val awaiting = new CountDownLatch(1)
        val interrupted = new AtomicBoolean(false)
        val shutdownNowCalled = new AtomicBoolean(false)
        val channel = new ManagedChannel {
          override def shutdown() = this
          override def isShutdown = true
          override def isTerminated = shutdownNowCalled.get()
          override def shutdownNow() = {
            shutdownNowCalled.set(true)
            this
          }
          override def awaitTermination(timeout: Long, unit: TimeUnit) = {
            awaiting.countDown()
            try {
              Thread.sleep(unit.toMillis(timeout))
              false
            } catch {
              case e: InterruptedException =>
                interrupted.set(true)
                throw e
            }
          }
          override def newCall[Req, Res](methodDescriptor: MethodDescriptor[Req, Res], callOptions: CallOptions) =
            throw new UnsupportedOperationException
          override def authority() = "test"
        }

        for {
          fiber <- ZChannel.shutdown(channel, 1.minute).fork
          _ <- ZIO.attemptBlocking(awaiting.await())
          exit <- fiber.interrupt
        } yield {
          assertTrue(exit.isInterrupted) &&
          assertTrue(interrupted.get()) &&
          assertTrue(shutdownNowCalled.get())
        }
      },
    ),
  ) @@ TestAspect.timeout(15.seconds)
}
