package zga.client

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.MethodDescriptor
import io.grpc.Status
import zga.error.Error
import zga.error.syntax.*
import zio.Scope
import zio.Trace
import zio.ZIO
import zio.stream.ZStream

/**
 * Starts gRPC calls on a [[ZChannel]], with backpressure on both the request
 * and the response side.
 *
 * A call can run in an uninterruptible region. For client-streaming and
 * bidirectional calls, sending and waiting for a response are interruptible
 * regardless, so that a call stops once it fails or has its result.
 * Single-request calls (`unary` and `serverStreaming`) run on the caller's
 * fiber and keep its interruptibility, except when a deadline is set: for all
 * call types, fetching headers under a deadline runs in forked fibers, is
 * interruptible regardless of the caller's region, and fails with
 * `DEADLINE_EXCEEDED` if it does not complete in time.
 *
 * Only pulling a request keeps the interruptibility of the call: in an
 * uninterruptible region a request being pulled is left to finish, and sending
 * stops before the next. A call therefore does not end while a request is being
 * pulled, and in an uninterruptible region the requests must not wait on
 * something that only ending the call would provide, such as the responses
 * being consumed to the end.
 *
 * Interruptibility is changed only within the fibers a call forks, as an
 * uninterruptible caller can have an interruption pending, which the caller's
 * fiber would act on in an interruptible region.
 *
 * @note
 *   Ported from `zio_grpc` v0.6.3
 *   ([[https://github.com/scalapb/zio-grpc/blob/v0.6.3/core/src/main/scalajvm/scalapb/zio_grpc/client/ClientCalls.scala]])
 */
object ClientCalls {

  private[client] def newCall[Req, Res](
    channel: ZChannel,
    method: MethodDescriptor[Req, Res],
    options: CallOptions,
  )(using Trace): ZIO[Scope, Nothing, ZClientCall[Req, Res]] = {
    val call = channel.newCall(method, options)
    ZIO.acquireReleaseExit(call)((call, exit) => {
      val message = exit.causeOption match {
        case Some(cause) if cause.isInterrupted => "ZIO Interrupted"
        case Some(cause) if cause.isDie => "ZIO Died"
        case Some(_) => "ZIO Failure"
        case None => "ZIO Success"
      }
      call.cancel(message).ignore
    })
  }

  def unary[Req, Res](
    channel: ZChannel,
    method: MethodDescriptor[Req, Res],
    options: CallOptions,
    headers: ZIO[Any, Status, SafeMetadata],
    routing: List[Routing.Parameter[Req]],
    req: Req,
  )(using Trace): ZIO[Any, Error, Res] = ZIO.scoped[Any](for {
    metadata <- Routing.fetchHeadersWithinDeadline(headers, Option(options.getDeadline)).handleStatus
    _ <- Routing.setRequestParams(metadata, req, routing)
    call <- newCall(channel, method, options)
    response <- singleRequestUnaryCall(call, metadata, req)
  } yield response)

  def serverStreaming[Req, Res](
    channel: ZChannel,
    method: MethodDescriptor[Req, Res],
    options: CallOptions,
    headers: ZIO[Any, Status, SafeMetadata],
    routing: List[Routing.Parameter[Req]],
    req: Req,
  )(using Trace): ZStream[Any, Error, Res] = {
    val start = for {
      metadata <- Routing.fetchHeadersWithinDeadline(headers, Option(options.getDeadline)).handleStatus
      _ <- Routing.setRequestParams(metadata, req, routing)
      call <- newCall(channel, method, options)
    } yield (metadata, call)
    ZStream.scoped[Any](start).flatMap { (metadata, call) =>
      singleRequestStreamingCall(call, metadata, req)
    }
  }

  def clientStreaming[R, Req, Res](
    channel: ZChannel,
    method: MethodDescriptor[Req, Res],
    options: CallOptions,
    headers: ZIO[Any, Status, SafeMetadata],
    routing: List[Routing.Parameter[Req]],
    req: ZStream[R, Status, Req],
  )(using Trace): ZIO[R, Error, Res] = ZIO.scoped[R](for {
    (metadata, requests) <- Routing.setFirstRequestParams(headers, req, routing, Option(options.getDeadline)).handleStatus
    call <- newCall(channel, method, options)
    response <- streamingRequestUnaryCall(call, metadata, requests)
  } yield response)

  def bidirectional[R, Req, Res](
    channel: ZChannel,
    method: MethodDescriptor[Req, Res],
    options: CallOptions,
    headers: ZIO[Any, Status, SafeMetadata],
    routing: List[Routing.Parameter[Req]],
    req: ZStream[R, Status, Req],
  )(using Trace): ZStream[R, Error, Res] = {
    val start = for {
      (metadata, requests) <- Routing.setFirstRequestParams(headers, req, routing, Option(options.getDeadline)).handleStatus
      call <- newCall(channel, method, options)
    } yield (metadata, requests, call)
    ZStream.scoped[R](start).flatMap { (metadata, requests, call) =>
      streamingRequestStreamingCall(call, metadata, requests)
    }
  }

  // Starts a single-request call, requests responses, sends `req`, and half-closes
  // on the caller's fiber without forking or allocating a `RequestSender`.
  private def sendOneRequest[Req, Res](
    call: ZClientCall[Req, Res],
    listener: ClientCall.Listener[Res],
    headers: SafeMetadata,
    responses: Int,
    req: Req,
    isStopped: => Boolean,
  )(using Trace): ZIO[Any, Status, Unit] = {
    def whileOpen(effect: ZIO[Any, Status, Unit]) = ZIO.suspendSucceed(if (isStopped) ZIO.unit else effect)

    call.start(listener, headers) *>
      whileOpen(call.request(responses)) *>
      whileOpen(call.sendMessage(req)) *>
      whileOpen(call.halfClose())
  }

  // Starts the call, then sends the requests and half-closes it.
  // Everything is interruptible; pulling a request keeps the call's
  // interruptibility.
  private def sendRequests[R, Req, Res](
    call: ZClientCall[Req, Res],
    listener: ClientCall.Listener[Res],
    headers: SafeMetadata,
    responses: Int,
    requests: ZStream[R, Status, Req],
  )(using Trace): ZIO[R, Status, Unit] = RequestSender.make(call).flatMap { sender =>
    ZIO.interruptibleMask { restore =>
      call.start(sender.listener(listener), headers) *>
        sender.request(responses) *>
        sendAll(sender, restore, requests) *>
        sender.halfClose
    }
  }

  // Sends the requests until they end or the call closes, without pulling
  // another request once it has closed. The requests are pulled rather than
  // run, so that `restore` applies to pulling alone, leaving sending
  // interruptible. `restore` gives pulling the interruptibility of the call.
  private def sendAll[R, Req](
    sender: RequestSender[Req],
    restore: ZIO.InterruptibilityRestorer,
    req: ZStream[R, Status, Req],
  )(using Trace): ZIO[R, Status, Unit] = ZIO.scoped[R] {
    restore(req.toPull).flatMap { pull =>
      def loop: ZIO[R, Status, Unit] = restore(pull.unsome).flatMap {
        case None => ZIO.unit
        case Some(messages) => ZIO.forall(messages)(sender.send).flatMap(ZIO.whenDiscard(_)(loop))
      }
      loop
    }
  }

  private def singleRequestUnaryCall[Req, Res](
    call: ZClientCall[Req, Res],
    headers: SafeMetadata,
    req: Req,
  )(using Trace): ZIO[Any, Error, Res] = UnaryClientCallListener.make[Res].flatMap { listener =>
    // request 2 so that a server that sends more than one response is
    // able to deliver it, letting the listener reject the protocol error
    sendOneRequest(call, listener, headers, 2, req, listener.isDone).handleStatus.foldZIO(
      err => if (listener.isDone) listener.result else ZIO.fail(err),
      _ => listener.result,
    )
  }

  private def streamingRequestUnaryCall[R, Req, Res](
    call: ZClientCall[Req, Res],
    headers: SafeMetadata,
    requests: ZStream[R, Status, Req],
  )(using Trace): ZIO[R, Error, Res] = UnaryClientCallListener.make[Res].flatMap { listener =>
    // request 2 so that a server that sends more than one response is
    // able to deliver it, letting the listener reject the protocol error
    val send = sendRequests(call, listener, headers, 2, requests).handleStatus.catchAll { err =>
      if (listener.isDone) ZIO.unit else ZIO.fail(err)
    }
    // interruptible even in an uninterruptible region
    val result = listener.result.interruptible
    // the server can close the call before every request is sent, for
    // example to reject it, so sending stops as soon as there is a result
    (send *> result).raceFirst(result)
  }

  private def singleRequestStreamingCall[Req, Res](
    call: ZClientCall[Req, Res],
    headers: SafeMetadata,
    req: Req,
  )(using Trace): ZStream[Any, Error, Res] = ZStream.unwrap(StreamingClientCallListener.make[Res].map { listener =>
    val send = sendOneRequest(call, listener, headers, 1, req, listener.isClosed).handleStatus.catchAll { err =>
      if (listener.isClosed) ZIO.unit else ZIO.fail(err)
    }
    ZStream.fromZIO(send).drain ++ listener.stream.tap(_ => requestNext(call, listener))
  })

  private def streamingRequestStreamingCall[R, Req, Res](
    call: ZClientCall[Req, Res],
    headers: SafeMetadata,
    requests: ZStream[R, Status, Req],
  )(using Trace): ZStream[R, Error, Res] = ZStream.unwrap(StreamingClientCallListener.make[Res].map { listener =>
    val send = sendRequests(call, listener, headers, 1, requests).handleStatus.catchAll { err =>
      if (listener.isClosed) ZIO.unit else ZIO.fail(err)
    }
    // the responses end when the server closes the call, even if requests are still being sent
    ZStream
      .fromZIO(send)
      .drain
      .merge(listener.streamInterruptible.tap(_ => requestNext(call, listener)), ZStream.HaltStrategy.Right)
  })

  private def requestNext[Req, Res](
    call: ZClientCall[Req, Res],
    listener: StreamingClientCallListener[Res],
  )(using Trace) = ZIO.unlessDiscard(listener.isClosed) {
    call.request(1).handleStatus.catchAll { err =>
      if (listener.isClosed) ZIO.unit else ZIO.fail(err)
    }
  }
}
