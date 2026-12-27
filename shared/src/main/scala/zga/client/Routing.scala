package zga.client

import io.grpc.Deadline
import io.grpc.Metadata
import io.grpc.Status
import zio.Chunk
import zio.Clock
import zio.Duration
import zio.Scope
import zio.Trace
import zio.ZIO
import zio.stream.ZStream

import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import scala.annotation.tailrec
import scala.collection.mutable

/**
 * Support for the `google.api.routing` method option, and for the implicit
 * routing parameters of a method's `google.api.http` path variables when it has
 * no routing option.
 *
 * A routed method's parameters are extracted from the request, or from the
 * first request of a client stream, and sent in the `x-goog-request-params`
 * metadata header so that Google's infrastructure can route the request. See
 * [[https://google.aip.dev/client-libraries/4222 AIP-4222: Routing headers]]
 * for the specification, and google/api/routing.proto for the annotation.
 */
object Routing {

  /**
   * A single routing parameter.
   *
   * `extract` returns the `x-goog-request-params` key-value pairs the request
   * contributes, or `Nil` when the parameter does not apply to it.
   */
  case class Parameter[A](extract: A => List[(String, String)])

  val RequestParamsKey = Metadata.Key.of("x-goog-request-params", Metadata.ASCII_STRING_MARSHALLER)

  /**
   * Adds the `x-goog-request-params` header to `headers`, unless it is already
   * present.
   */
  private[client] def setRequestParams[A](
    headers: Metadata,
    request: A,
    parameters: List[Parameter[A]],
  ): Unit = {
    if (parameters.nonEmpty && headers.get(RequestParamsKey) == null) {
      requestParams(request, parameters).foreach { value =>
        headers.put(RequestParamsKey, value)
      }
    }
  }

  /**
   * Creates call metadata and adds the `x-goog-request-params` header to it
   * from the first request of a client stream.
   *
   * The header must be set before the gRPC call is made, so this waits for
   * `requests` to emit its first request. gRPC cannot enforce `deadline` on a
   * call that has not been made yet, so this wait enforces it instead, in real
   * time as gRPC does: if the first request has not arrived by then, it fails
   * with `DEADLINE_EXCEEDED`. In an uninterruptible region, `requests` is not
   * interrupted, so once the deadline has passed it fails only when the first
   * request arrives, or the requests end, and never if they wait forever.
   *
   * The returned stream matches `requests`. Its resources are released when it
   * ends, or when the enclosing scope closes if it is not run to the end.
   */
  private[client] def setFirstRequestParams[R, A](
    requests: ZStream[R, Status, A],
    parameters: List[Parameter[A]],
    deadline: Option[Deadline],
  )(using Trace): ZIO[R & Scope, Status, (Metadata, ZStream[R, Status, A])] = {
    if (parameters.isEmpty) {
      ZIO.succeed(new Metadata -> requests)
    } else {
      ZIO.suspendSucceed {
        if (deadline.exists(_.isExpired)) {
          ZIO.fail(DeadlineAlreadyExceeded)
        } else {
          for {
            // a scope of its own, so that `requests` release when it ends rather than when the call ends
            scope <- ZIO.scopeWith(_.fork)
            pull <- scope.extend[R](requests.toPull)
            first <- deadline match {
              case None => firstChunk(pull)
              case Some(d) => firstChunk(pull).raceFirst(deadlineExceeded(d))
            }
          } yield {
            val metadata = new Metadata
            first.flatMap(_.headOption).foreach(setRequestParams(metadata, _, parameters))
            val stream = first match {
              case None => ZStream.empty
              case Some(chunk) => ZStream.fromChunk(chunk) ++ ZStream.repeatZIOChunkOption(pull)
            }
            metadata -> stream.ensuringWith(scope.close(_))
          }
        }
      }
    }
  }

  private def firstChunk[R, E, A](pull: ZIO[R, Option[E], Chunk[A]])(using Trace): ZIO[R, E, Option[Chunk[A]]] = {
    pull.unsome.flatMap {
      case Some(chunk) if chunk.isEmpty => firstChunk(pull)
      case other => ZIO.succeed(other)
    }
  }

  private val DeadlineAlreadyExceeded = Status.DEADLINE_EXCEEDED.withDescription("deadline exceeded before the call started")

  private val FirstRequestDeadlineExceeded = Status.DEADLINE_EXCEEDED.withDescription("deadline exceeded waiting for the first request")

  // the live clock, as the deadline is measured in real time, even when a test clock is in use,
  // and interruptible even in an uninterruptible region, so the sleep stops once the first request arrives
  private def deadlineExceeded(deadline: Deadline)(using Trace) = {
    Clock.ClockLive.sleep(remaining(deadline)).interruptible *> ZIO.fail(FirstRequestDeadlineExceeded)
  }

  private def remaining(deadline: Deadline) = Duration.fromNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS).max(0L))

  /**
   * Returns the `x-goog-request-params` value for the given request.
   *
   * Parameters are evaluated in order, so a later parameter with the same
   * header key wins ("last one wins").
   */
  private[zga] def requestParams[A](request: A, parameters: List[Parameter[A]]) = {
    val values = mutable.LinkedHashMap.empty[String, String]
    parameters.foreach(_.extract(request).foreach { case (key, value) => values.update(key, value) })
    Option.when(values.nonEmpty) {
      values.iterator.map { case (key, value) => s"${encode(key)}=${encode(value)}" }.mkString("&")
    }
  }

  /** A parameter that sends the whole field value, keyed by the field name. */
  private[zga] def parameter[A](field: String, fieldValue: A => Option[String]): Parameter[A] = {
    Parameter(request => fieldValue(request).filter(_.nonEmpty).toList.map(value => field -> value))
  }

  /** A parameter that extracts the value using a path template. */
  private[zga] def parameter[A](template: Template, fieldValue: A => Option[String]): Parameter[A] = {
    Parameter(request => fieldValue(request).filter(_.nonEmpty).toList.flatMap(value => extract(template, value)))
  }

  // a parsed `path_template`
  private[zga] case class Template(segments: List[Segment])

  private[zga] sealed trait Segment
  private[zga] object Segment {

    case object Single extends Segment // `*`: matches exactly one path segment

    case object Multi extends Segment // `**`: matches zero or more path segments

    case class Literal(value: String) extends Segment

    /** `{name}` or `{name=pattern}`: binds the matched value to `name`. */
    case class Variable(name: String, pattern: List[Segment]) extends Segment
  }

  /**
   * Extracts the named key-value pairs from a field value using a parsed path
   * template. Returns an empty list when the value does not match the template.
   */
  private[zga] def extract(template: Template, value: String): List[(String, String)] = {
    // a limit of -1 keeps trailing empty segments, so "projects/p/" does not match `projects/*`
    val segments = value.split("/", -1)
    matchSegments(template.segments, segments, 0, segments.length).getOrElse(Nil)
  }

  // Matching is greedy and left-to-right: every wildcard and variable tries to
  // consume as many segments as possible first, backtracking when the rest of
  // the template does not match. When either side of a `**` or variable has a
  // fixed segment count, only that single split is tried.
  private def matchSegments(
    template: List[Segment],
    value: Array[String],
    start: Int,
    end: Int,
  ): Option[List[(String, String)]] = {
    template match {
      case Nil =>
        if (start == end) Some(Nil) else None
      case Segment.Single :: rest =>
        if (start < end && value(start).nonEmpty) matchSegments(rest, value, start + 1, end) else None
      case Segment.Literal(literal) :: rest =>
        if (start < end && value(start) == literal) matchSegments(rest, value, start + 1, end) else None
      case Segment.Multi :: Nil =>
        Some(Nil)
      case Segment.Multi :: rest =>
        fixedLength(rest) match {
          case Some(count) =>
            if (end - start >= count) matchSegments(rest, value, end - count, end) else None
          case None =>
            (end to start by -1).view.flatMap(next => matchSegments(rest, value, next, end)).headOption
        }
      case Segment.Variable(name, pattern) :: rest =>
        // A variable must bind a non-empty value. `**` can match zero segments
        // or a single empty segment (e.g. a trailing slash), but binding the
        // variable to "" would only produce a useless empty request param, so
        // such a match is treated as no match.
        def matchSplit(next: Int): Option[List[(String, String)]] = {
          if (next <= start || next > end || (next == start + 1 && value(start).isEmpty)) {
            None
          } else {
            for {
              bindings <- matchSegments(pattern, value, start, next)
              remaining <- matchSegments(rest, value, next, end)
            } yield {
              val bound = if (next == start + 1) value(start) else value.view.slice(start, next).mkString("/")
              (name -> bound) :: bindings ::: remaining
            }
          }
        }

        fixedLength(pattern) match {
          case Some(count) =>
            matchSplit(start + count)
          case None =>
            fixedLength(rest) match {
              case Some(count) => matchSplit(end - count)
              case None => (end to start + 1 by -1).view.flatMap(matchSplit).headOption
            }
        }
    }
  }

  // Exact segment count when a pattern contains no `**`, or `None` otherwise.
  private def fixedLength(segments: List[Segment]): Option[Int] = {
    @tailrec
    def loop(remaining: List[Segment], total: Int): Option[Int] = remaining match {
      case Nil => Some(total)
      case (Segment.Single | Segment.Literal(_)) :: rest => loop(rest, total + 1)
      case Segment.Variable(_, pattern) :: rest => loop(pattern ::: rest, total)
      case Segment.Multi :: _ => None
    }

    loop(segments, 0)
  }

  // https://github.com/googleapis/google-cloud-java/blob/gax/v2.86.0/sdk-platform-java/gax-java/gax/src/main/java/com/google/api/gax/rpc/RequestUrlParamsEncoder.java#L76
  private def encode(value: String) = {
    val builder = new StringBuilder
    value.getBytes(StandardCharsets.UTF_8).foreach { byte =>
      val character = (byte & 0xff).toChar
      if (isUnreserved(character)) {
        val _ = builder.append(character)
      } else {
        val _ = builder.append('%').append(hexDigit((byte >> 4) & 0xf)).append(hexDigit(byte & 0xf))
      }
    }
    builder.toString
  }

  private def isUnreserved(character: Char): Boolean = {
    (character >= 'a' && character <= 'z') ||
    (character >= 'A' && character <= 'Z') ||
    (character >= '0' && character <= '9') ||
    "-._~".contains(character)
  }

  private def hexDigit(value: Int): Char = "0123456789ABCDEF".charAt(value & 0xf)
}
