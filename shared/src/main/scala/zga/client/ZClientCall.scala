package zga.client

import io.grpc.ClientCall
import io.grpc.ClientCall.Listener
import io.grpc.Metadata
import io.grpc.Status
import zio.Trace
import zio.ZIO

private[client] open class ZClientCall[Req, Res](private val call: ClientCall[Req, Res]) {
  def start(listener: Listener[Res], headers: Metadata)(using Trace): ZIO[Any, Status, Unit] = attempt(call.start(listener, headers))
  def request(numMessages: Int)(using Trace): ZIO[Any, Status, Unit] = attempt(call.request(numMessages))
  def cancel(message: String)(using Trace): ZIO[Any, Status, Unit] = attempt(call.cancel(message, null))
  def isReady(using Trace): ZIO[Any, Status, Boolean] = attempt(call.isReady)
  def halfClose()(using Trace): ZIO[Any, Status, Unit] = attempt(call.halfClose())
  def sendMessage(message: Req)(using Trace): ZIO[Any, Status, Unit] = attempt(call.sendMessage(message))

  private def attempt[A](effect: => A)(using Trace) = ZIO.attempt(effect).mapError(Status.fromThrowable(_))
}
