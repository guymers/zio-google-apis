package zga.client

import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.Status
import zga.error.Error
import zio.Cause
import zio.Exit
import zio.Trace
import zio.ZIO

import java.util.concurrent.CompletableFuture
import scala.util.control.NonFatal

/**
 * Tracks the gRPC unary call lifecycle and completes a
 * [[java.util.concurrent.CompletableFuture]] directly from gRPC callbacks
 * without running them through the ZIO runtime.
 *
 * @note
 *   Originally ported from `zio_grpc` v0.6.3
 *   ([[https://github.com/scalapb/zio-grpc/blob/v0.6.3/core/src/main/scalajvm/scalapb/zio_grpc/client/UnaryClientCallListener.scala]]),
 *   with intentional differences:
 *   - a successful call yields only its response message, dropping the response
 *     headers and trailers that upstream carries in `ResponseContext`
 *   - a protocol error fails the call straight away, rather than cancelling it
 *     and waiting for the `CANCELLED` status
 *   - callbacks update internal state and complete a `CompletableFuture`
 *     directly instead of running `Ref`/`Promise` through the ZIO runtime
 */
class UnaryClientCallListener[Res] private[client] (
  future: CompletableFuture[Exit[Error, Res]],
) extends ClientCall.Listener[Res] {
  import UnaryCallState.*

  // gRPC serializes `ClientCall.Listener` callbacks per call, so `onHeaders`,
  // `onMessage`, and `onClose` never run concurrently; `@volatile` still
  // ensures visibility across threads.
  @volatile private var state: UnaryCallState[Res] = UnaryCallState.Initial

  override def onHeaders(headers: Metadata) = update {
    case Initial => HeadersReceived
    case HeadersReceived | ResponseReceived(_) => Failure("onHeaders already called")
    case f @ Failure(_) => f
  }

  override def onMessage(message: Res) = update {
    case Initial => Failure("onMessage called before onHeaders")
    case HeadersReceived => ResponseReceived(message)
    case ResponseReceived(_) => Failure("onMessage called more than once for unary call")
    case f @ Failure(_) => f
  }

  // Fail on the first protocol error, as only 2 messages are requested and the
  // call would otherwise stall until its deadline. `ClientCalls` cancels the
  // call when its scope closes after this failure.
  private def update(f: UnaryCallState[Res] => UnaryCallState[Res]): Unit = run(Error.emptyMetadata) {
    val current = state
    val next = f(current)
    state = next
    (current, next) match {
      case (Failure(_), _) => ()
      case (_, Failure(msg)) =>
        complete(Exit.failCause(Error.fromStatusAndTrailers(Status.INTERNAL.withDescription(msg), Error.emptyMetadata)))
      case _ => ()
    }
  }

  // has no effect after a protocol error, as that has already failed the call
  override def onClose(status: Status, trailers: Metadata) = run(trailers) {
    val exit = state match {
      case _ if !status.isOk => Exit.failCause(Error.fromStatusAndTrailers(status, trailers))
      case ResponseReceived(message) => Exit.succeed(message)
      case _ => Exit.failCause(Error.fromStatusAndTrailers(Status.INTERNAL.withDescription("No data received"), trailers))
    }
    complete(exit)
  }

  private def run(trailers: Metadata)(body: => Unit): Unit = try {
    body
  } catch {
    case NonFatal(t) =>
      def metadata = Option(trailers).getOrElse(Error.emptyMetadata)
      complete(Exit.failCause(Cause.fail(CallbackFailure(Cause.die(t), metadata))))
  }

  private def complete(exit: Exit[Error, Res]): Unit = {
    val _ = future.complete(exit)
  }

  private[client] def isDone: Boolean = future.isDone

  // No canceler on `ZIO.async`: `ClientCalls` attaches at most two waiters
  // (`raceFirst` in client-streaming calls), and closing the call's scope
  // cancels the RPC so `future` completes and releases any interrupted waiter.
  private[client] def result(using Trace): ZIO[Any, Error, Res] = ZIO.suspendSucceed {
    val done = future.getNow(null)
    if (done != null) {
      done
    } else
      ZIO.async[Any, Error, Res] { cb =>
        val _ = future.whenComplete((exit, _) => cb(exit))
      }
  }
}

object UnaryClientCallListener {

  private[client] def make[Res](using Trace): ZIO[Any, Nothing, UnaryClientCallListener[Res]] = ZIO.succeed {
    new UnaryClientCallListener[Res](new CompletableFuture[Exit[Error, Res]]())
  }
}

private sealed trait UnaryCallState[+Res]
private object UnaryCallState {
  case object Initial extends UnaryCallState[Nothing]
  case object HeadersReceived extends UnaryCallState[Nothing]
  case class ResponseReceived[Res](message: Res) extends UnaryCallState[Res]
  case class Failure(s: String) extends UnaryCallState[Nothing]
}
