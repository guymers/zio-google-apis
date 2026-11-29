package zga.client

import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.Status
import zga.error.Error
import zio.Cause
import zio.Chunk
import zio.ChunkBuilder
import zio.Exit
import zio.Trace
import zio.ZIO
import zio.stream.Take
import zio.stream.ZStream

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

// ported from `zio_grpc` v0.6.3, with two intentional differences:
// - the stream carries only response messages, dropping the `ResponseFrame` headers and trailers of a successful call
// - the response window is a fixed one message instead of upstream's configurable `prefetch`
// https://github.com/scalapb/zio-grpc/blob/v0.6.3/core/src/main/scalajvm/scalapb/zio_grpc/client/StreamingClientCallListener.scala

class StreamingClientCallListener[Res] private[client] (
  queue: ConcurrentLinkedQueue[Exit[Option[Error], Chunk[Res]]],
  waiter: AtomicReference[ZIO[Any, Nothing, Unit] => Unit],
  closed: AtomicBoolean,
  shutdown: AtomicBoolean,
) extends ClientCall.Listener[Res] {

  override def onMessage(message: Res): Unit = offer(Error.emptyMetadata)(Take.single(message))

  override def onClose(status: Status, trailers: Metadata): Unit = {
    closed.set(true)
    offer(Option(trailers).getOrElse(Error.emptyMetadata)) {
      if (status.isOk) {
        Take.end
      } else {
        Take.failCause(Error.fromStatusAndTrailers(status, trailers))
      }
    }
  }

  private[client] def isClosed: Boolean = closed.get()

  private def offer(trailers: Metadata)(take: => Take[Error, Res]): Unit = {
    if (!shutdown.get()) {
      val item =
        try take
        catch {
          case NonFatal(t) => Take.failCause(Cause.fail(CallbackFailure(Cause.die(t), trailers)))
        }
      val _ = queue.add(item.exit)
      val cb = waiter.getAndSet(null)
      if (cb != null) cb(ZIO.unit)
      if (shutdown.get()) {
        queue.clear()
      }
    }
  }

  private def drainAvailable(): Chunk[Take[Error, Res]] = {
    val first = queue.poll()
    if (first == null) Chunk.empty
    else {
      val second = queue.poll()
      if (second == null) Chunk.single(Take(first))
      else {
        val builder = ChunkBuilder.make[Take[Error, Res]]()
        val _ = builder.addOne(Take(first))
        val _ = builder.addOne(Take(second))
        var count = 2
        var more = true
        while (more && count < ZStream.DefaultChunkSize) {
          val next = queue.poll()
          if (next == null) more = false
          else {
            val _ = builder.addOne(Take(next))
            count += 1
          }
        }
        builder.result()
      }
    }
  }

  private def takeBatch(using Trace): ZIO[Any, Nothing, Chunk[Take[Error, Res]]] = ZIO.suspendSucceed {
    val batch = drainAvailable()
    if (batch.nonEmpty) ZIO.succeed(batch)
    else {
      ZIO.asyncInterrupt[Any, Nothing, Unit] { cb =>
        waiter.set(cb)
        // Re-check after publishing `waiter` so an item enqueued just before
        // `waiter.set` cannot miss the wakeup. Only return `Right` when our CAS
        // reclaims `cb`, guaranteeing no producer will also invoke `cb`.
        if (!queue.isEmpty && waiter.compareAndSet(cb, null)) {
          Right(ZIO.unit)
        } else {
          Left(ZIO.succeed { val _ = waiter.compareAndSet(cb, null) })
        }
      } *> takeBatch
    }
  }

  private[client] def stream(using Trace): ZStream[Any, Error, Res] = stream(interruptible = false)

  private[client] def stream(interruptible: Boolean)(using Trace): ZStream[Any, Error, Res] = {
    val next = if (interruptible) takeBatch.interruptible else takeBatch
    ZStream
      .repeatZIOChunk(next)
      .ensuring(ZIO.succeed {
        shutdown.set(true)
        queue.clear()
        val cb = waiter.getAndSet(null)
        if (cb != null) cb(ZIO.unit)
      })
      .flattenTake
  }
}

object StreamingClientCallListener {

  private[client] def make[Res](using Trace): ZIO[Any, Nothing, StreamingClientCallListener[Res]] = ZIO.succeed {
    new StreamingClientCallListener[Res](
      new ConcurrentLinkedQueue[Exit[Option[Error], Chunk[Res]]],
      new AtomicReference[ZIO[Any, Nothing, Unit] => Unit](null),
      new AtomicBoolean(false),
      new AtomicBoolean(false),
    )
  }
}
