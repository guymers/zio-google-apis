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
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

/**
 * Buffers response messages and the terminal status from gRPC callbacks into a
 * single-consumer `ZStream` without running callbacks through the ZIO runtime.
 *
 * Response headers and trailers of a successful call are dropped, and flow
 * control (a fixed 1-message window) is driven by [[ClientCalls]].
 */
class StreamingClientCallListener[Res] private[client] (
  queue: ConcurrentLinkedQueue[Exit[Option[Error], Chunk[Res]]],
  waiter: AtomicReference[ZIO[Any, Nothing, Unit] => Unit],
) extends ClientCall.Listener[Res] {

  @volatile private var closed = false
  @volatile private var shutdown = false

  override def onMessage(message: Res) = offer(Error.emptyMetadata)(Take.single(message))

  override def onClose(status: Status, trailers: Metadata) = {
    closed = true
    offer(Option(trailers).getOrElse(Error.emptyMetadata)) {
      if (status.isOk) {
        Take.end
      } else {
        Take.failCause(Error.fromStatusAndTrailers(status, trailers))
      }
    }
  }

  private[client] def isClosed: Boolean = closed

  private def offer(trailers: => Metadata)(take: => Take[Error, Res]): Unit = {
    if (!shutdown) {
      val item = try {
        take
      } catch {
        case NonFatal(t) => Take.failCause(Cause.fail(CallbackFailure(Cause.die(t), trailers)))
      }
      // Publish the item before checking `waiter` and `shutdown` (Dekker ordering):
      // - pairs with `takeBatch` (`waiter.set` then `queue.isEmpty`) so a wakeup is never missed
      // - pairs with `stream`'s `ensuring` (`shutdown = true` then `queue.clear`) so no item is retained after shutdown
      val _ = queue.add(item.exit)
      val cb = waiter.getAndSet(null)
      if (cb != null) {
        cb(ZIO.unit)
      }
      if (shutdown) {
        queue.clear()
      }
    }
  }

  private[client] def stream(using Trace): ZStream[Any, Error, Res] = _stream(interruptible = false)

  private[client] def streamInterruptible(using Trace): ZStream[Any, Error, Res] = _stream(interruptible = true)

  private[client] def _stream(interruptible: Boolean)(using Trace): ZStream[Any, Error, Res] = {
    val next = if (interruptible) takeBatch.interruptible else takeBatch
    ZStream
      .repeatZIOChunk(next)
      .ensuring(ZIO.succeed {
        shutdown = true
        queue.clear()
        val cb = waiter.getAndSet(null)
        if (cb != null) cb(ZIO.unit)
      })
      .flattenTake
  }

  private def takeBatch(using Trace): ZIO[Any, Nothing, Chunk[Take[Error, Res]]] = ZIO.suspendSucceed {
    val batch = drainAvailable()
    if (batch.nonEmpty) {
      ZIO.succeed(batch)
    } else {
      ZIO.asyncInterrupt[Any, Nothing, Unit] { cb =>
        // Unconditional `set` is safe because `stream` is single-consumer and
        // `waiter` is always cleared back to `null` before `takeBatch` can be
        // entered again (by a producer's `getAndSet`, the CAS below, or the
        // interruption finalizer).
        waiter.set(cb)
        // Re-check `queue.isEmpty` after publishing `waiter` (Dekker ordering
        // with `offer`) so an item enqueued just before `waiter.set` cannot miss
        // the wakeup. Only return `Right` when our CAS reclaims `cb`,
        // guaranteeing no producer will also invoke `cb`.
        if (!queue.isEmpty && waiter.compareAndSet(cb, null)) {
          Right(ZIO.unit)
        } else {
          Left(ZIO.succeed { val _ = waiter.compareAndSet(cb, null) })
        }
      } *> takeBatch
    }
  }

  // Drains up to `ZStream.DefaultChunkSize` items, avoiding `ChunkBuilder`
  // allocation in the common 0- or 1-item case.
  private def drainAvailable(): Chunk[Take[Error, Res]] = {
    val first = queue.poll()
    if (first == null) {
      Chunk.empty
    } else {
      val second = queue.poll()
      if (second == null) {
        Chunk.single(Take(first))
      } else {
        val builder = ChunkBuilder.make[Take[Error, Res]]()
        val _ = builder.addOne(Take(first))
        val _ = builder.addOne(Take(second))
        var count = 2
        var more = true
        while (more && count < ZStream.DefaultChunkSize) {
          val next = queue.poll()
          if (next == null) {
            more = false
          } else {
            val _ = builder.addOne(Take(next))
            count += 1
          }
        }
        builder.result()
      }
    }
  }
}

object StreamingClientCallListener {

  private[client] def make[Res](using Trace): ZIO[Any, Nothing, StreamingClientCallListener[Res]] = ZIO.succeed {
    new StreamingClientCallListener[Res](
      queue = new ConcurrentLinkedQueue[Exit[Option[Error], Chunk[Res]]],
      waiter = new AtomicReference[ZIO[Any, Nothing, Unit] => Unit](null),
    )
  }
}
