package zga.client

import io.grpc.Deadline
import io.grpc.Metadata
import io.grpc.Status
import zio.Chunk
import zio.Exit
import zio.Promise
import zio.Ref
import zio.ZIO
import zio.durationInt
import zio.stream.ZStream
import zio.test.TestAspect
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*

object RoutingTest extends ZIOSpecDefault {

  private val tableName = "projects/proj_foo/instances/instance_bar/tables/table_baz"

  private val single = Routing.Segment.Single
  private val multi = Routing.Segment.Multi

  private def literal(value: String): Routing.Segment = Routing.Segment.Literal(value)

  private def variable(name: String, pattern: Routing.Segment*): Routing.Segment = {
    Routing.Segment.Variable(name, pattern.toList)
  }

  private def template(segments: Routing.Segment*): Routing.Template = Routing.Template(segments.toList)

  private def extract(template: Routing.Template, value: String) = Routing.extract(template, value)

  private case class Request(name: String)

  // the request of AIP-4222's "last one wins" example
  private case class TopicRequest(parent: String, billingProject: String)

  private val projectPattern: Routing.Template =
    template(variable("project", literal("projects"), single), multi)

  private val subprojectPattern: Routing.Template =
    template(variable("project", literal("projects"), single, literal("subprojects"), single), multi)

  private val nameParameter: List[Routing.Parameter[Request]] =
    List(Routing.parameter("name", (request: Request) => Some(request.name)))

  override val spec = suite("Routing")(
    suite("path templates")(
      test("extracts the whole field") {
        assertTrue(extract(template(variable("table_name", multi)), tableName) == List("table_name" -> tableName))
      },
      test("matches a well-formed value") {
        val table = template(variable("table_name", literal("projects"), single, literal("instances"), single, multi))
        assertTrue(extract(table, tableName) == List("table_name" -> tableName))
      },
      test("extracts nothing from a value that does not match the template") {
        val table = template(variable("table_name", literal("regions"), single, literal("zones"), single, multi))
        assertTrue(extract(table, tableName).isEmpty)
      },
      test("extracts a prefix of the value") {
        val routing = template(variable("routing_id", literal("projects"), single), multi)
        assertTrue(extract(routing, tableName) == List("routing_id" -> "projects/proj_foo"))
      },
      test("extracts a middle segment followed by a double wildcard") {
        val instance = template(literal("projects"), single, variable("instance_id", literal("instances"), single), multi)
        assertTrue(extract(instance, tableName) == List("instance_id" -> "instances/instance_bar"))
      },
      test("extracts a middle segment followed by literal segments") {
        val location = template(literal("projects"), single, variable("table_location", literal("instances"), single), literal("tables"), single)
        assertTrue(extract(location, tableName) == List("table_location" -> "instances/instance_bar"))
      },
      test("extracts a suffix segment") {
        val profile = template(literal("profiles"), variable("routing_id", single))
        assertTrue(extract(profile, "profiles/prof_qux") == List("routing_id" -> "prof_qux"))
      },
      test("a double wildcard after a variable matches zero segments") {
        val location = template(literal("projects"), single, literal("locations"), variable("location", single), multi)
        assertTrue(extract(location, "projects/p/locations/l") == List("location" -> "l"))
      },
      // AIP-4222: "a path_template like `foo/**` matches all of the following:
      // `foo`, `foo/`, `foo/bar/baz`"
      test("a double wildcard inside a variable matches zero or more segments") {
        val foo = template(variable("name", literal("foo"), multi))
        assertTrue(extract(foo, "foo") == List("name" -> "foo")) &&
        assertTrue(extract(foo, "foo/") == List("name" -> "foo/")) &&
        assertTrue(extract(foo, "foo/bar/baz") == List("name" -> "foo/bar/baz"))
      },
      test("extracts several segments before a double wildcard") {
        val instances = template(variable("routing_id", literal("projects"), single, literal("instances"), single), multi)
        assertTrue(extract(instances, tableName) == List("routing_id" -> "projects/proj_foo/instances/instance_bar"))
      },
      // AIP-4222: routing_parameters { field: "parent" path_template: "{project=projects/*}/**" }
      test("extracts the projects/* part of the AIP-4222 example") {
        assertTrue(extract(projectPattern, "projects/100/subprojects/200/foo") == List("project" -> "projects/100")) &&
        assertTrue(extract(projectPattern, "projects/100") == List("project" -> "projects/100"))
      },
      // AIP-4222: routing_parameters { field: "parent"
      //   path_template: "{project=projects/*/subprojects/*}/**" }
      test("extracts the projects/*/subprojects/* part of the AIP-4222 example") {
        val value = "projects/100/subprojects/200/foo"
        assertTrue(extract(subprojectPattern, value) == List("project" -> "projects/100/subprojects/200")) &&
        // the more specific pattern does not match without a subproject
        assertTrue(extract(subprojectPattern, "projects/100").isEmpty)
      },
      // AIP-4222: "It is acceptable to omit the path_template field altogether. An
      // omitted path_template is equivalent to a path_template with the same
      // resource ID name as the field and the pattern `**`"
      test("an omitted path_template sends the whole field, as `{field=**}` does") {
        val whole = Routing.parameter("parent", (request: TopicRequest) => Some(request.parent))
        val matched = Routing.parameter(template(variable("parent", multi)), (request: TopicRequest) => Some(request.parent))
        assertTrue(
          Routing.requestParams(TopicRequest("projects/100/foo", ""), List(whole)) ==
            Routing.requestParams(TopicRequest("projects/100/foo", ""), List(matched)),
        )
      },
      test("a trailing slash is an empty segment, which `*` does not match") {
        val project = template(variable("name", literal("projects"), single))
        assertTrue(extract(project, "projects/p/").isEmpty)
      },
      test("a variable must bind a non-empty value") {
        val trailing = template(variable("routing_id", multi), literal("foo"))
        val prefixed = template(literal("projects"), variable("project", multi))
        val whole = template(variable("name", multi))
        assertTrue(extract(trailing, "foo").isEmpty) &&
        assertTrue(extract(trailing, "/foo").isEmpty) &&
        assertTrue(extract(prefixed, "projects/").isEmpty) &&
        assertTrue(extract(whole, "").isEmpty)
      },
      test("a variable binds the segments before a following literal") {
        val trailing = template(variable("routing_id", multi), literal("foo"))
        assertTrue(extract(trailing, "bar/foo") == List("routing_id" -> "bar"))
      },
      test("handles long slash-filled values without quadratic blowup") {
        val many = "a/" * 50000
        val slashes = "/" * 50000
        val bucket = template(variable("bucket", literal("projects"), single, literal("buckets"), single), multi)
        val location = template(literal("projects"), single, literal("locations"), variable("location", single), multi)
        val exactLocation = template(literal("projects"), single, literal("locations"), variable("location", single))
        val trailingVar = template(variable("table_name", literal("projects"), single, literal("instances"), single, multi))
        val beforeLiteral = template(variable("routing_id", multi), literal("foo"))

        assertTrue(extract(bucket, s"projects/_/buckets/my-bucket/$many") == List("bucket" -> "projects/_/buckets/my-bucket")) &&
        assertTrue(extract(bucket, slashes).isEmpty) &&
        assertTrue(extract(location, s"projects/p/locations/us-central1/$many") == List("location" -> "us-central1")) &&
        assertTrue(extract(exactLocation, s"projects/p/locations/l/$many").isEmpty) &&
        assertTrue(extract(trailingVar, s"projects/p/instances/i/$many") == List("table_name" -> s"projects/p/instances/i/$many")) &&
        assertTrue(extract(beforeLiteral, s"${many}foo") == List("routing_id" -> many.dropRight(1))) &&
        assertTrue(extract(beforeLiteral, s"${many}bar").isEmpty)
      },
    ),
    suite("request params metadata")(
      test("sets the header when it is absent") {
        val headers = new Metadata
        Routing.setRequestParams(headers, Request("some/name"), nameParameter)
        assertTrue(requestParams(headers) == List("name=some%2Fname"))
      },
      test("does not overwrite an existing header") {
        val headers = new Metadata
        headers.put(Routing.RequestParamsKey, "custom=1")
        Routing.setRequestParams(headers, Request("some/name"), nameParameter)
        assertTrue(requestParams(headers) == List("custom=1"))
      },
      test("sets nothing when the field is empty") {
        val headers = new Metadata
        Routing.setRequestParams(headers, Request(""), nameParameter)
        assertTrue(requestParams(headers).isEmpty)
      },
      // AIP-4222: "if a given request has a parent field with a value e.g.
      // projects/100/subprojects/200/foo, patterns in both first and second
      // routing_parameters will match it, but the second one will 'win' since it
      // is specified 'last'"
      test("the last matching parameter wins for a shared key") {
        val parameters = List(
          Routing.parameter(projectPattern, (request: TopicRequest) => Some(request.parent)),
          Routing.parameter(subprojectPattern, (request: TopicRequest) => Some(request.parent)),
          Routing.parameter(template(variable("project", multi)), (request: TopicRequest) => Some(request.billingProject)),
        )
        assertTrue(
          Routing.requestParams(TopicRequest("projects/100/subprojects/200/foo", ""), parameters) ==
            Some("project=projects%2F100%2Fsubprojects%2F200"),
        ) &&
        // a non-empty billing_project is specified last, so it wins outright
        assertTrue(
          Routing.requestParams(TopicRequest("projects/100/subprojects/200/foo", "profiles/prof_qux"), parameters) ==
            Some("project=profiles%2Fprof_qux"),
        )
      },
      // AIP-4222: "If all the routing parameters with the same resource ID segment
      // name have failed to match the field ... the key-value pair ... must not be sent"
      test("sends nothing when no pattern matches the field") {
        val parameters = List(
          Routing.parameter(projectPattern, (request: TopicRequest) => Some(request.parent)),
          Routing.parameter(subprojectPattern, (request: TopicRequest) => Some(request.parent)),
        )
        assertTrue(Routing.requestParams(TopicRequest("not-a-project", ""), parameters).isEmpty)
      },
      // AIP-4222: "Both the key and the value must be URL-encoded per RFC 6570 §3.2.2"
      test("percent-encodes the value") {
        assertTrue(Routing.requestParams(Request("a b/c:d?e"), nameParameter) == Some("name=a%20b%2Fc%3Ad%3Fe"))
      },
      // AIP-4222: "if there is more than one key-value pair to be sent, the `&`
      // character is used as the separator"
      test("joins several parameters with `&`") {
        val parameters = List(
          Routing.parameter("parent", (request: TopicRequest) => Some(request.parent)),
          Routing.parameter("billing_project", (request: TopicRequest) => Some(request.billingProject)),
        )
        assertTrue(
          Routing.requestParams(TopicRequest("projects/1", "profiles/2"), parameters) ==
            Some("parent=projects%2F1&billing_project=profiles%2F2"),
        )
      },
    ),
    suite("first request params metadata")(
      test("sets the header from the first request and keeps every request") {
        val requests = ZStream(Request("first"), Request("second")) ++ ZStream(Request("third"))
        for {
          result <- ZIO.scoped {
            Routing.setFirstRequestParams(requests, nameParameter, None).flatMap { (headers, stream) =>
              stream.runCollect.map(headers -> _)
            }
          }
          (headers, sent) = result
          values = requestParams(headers)
        } yield {
          assertTrue(values == List("name=first")) &&
          assertTrue(sent == Chunk(Request("first"), Request("second"), Request("third")))
        }
      },
      test("skips an empty first chunk") {
        val requests = ZStream.fromChunk(Chunk.empty[Request]) ++ ZStream(Request("first"))
        for {
          result <- ZIO.scoped {
            Routing.setFirstRequestParams(requests, nameParameter, None).flatMap { (headers, stream) =>
              stream.runCollect.map(headers -> _)
            }
          }
          (headers, sent) = result
          values = requestParams(headers)
        } yield {
          assertTrue(values == List("name=first")) &&
          assertTrue(sent == Chunk(Request("first")))
        }
      },
      test("sets nothing when there are no requests") {
        for {
          result <- ZIO.scoped {
            Routing.setFirstRequestParams(ZStream.empty, nameParameter, None).flatMap { (headers, stream) =>
              stream.runCollect.map(headers -> _)
            }
          }
          (headers, sent) = result
          values = requestParams(headers)
        } yield {
          assertTrue(values.isEmpty) &&
          assertTrue(sent.isEmpty)
        }
      },
      test("does not pull a request when there are no parameters") {
        for {
          pulled <- Ref.make(0)
          requests = ZStream(Request("first")).tap(_ => pulled.update(_ + 1))
          result <- ZIO.scoped {
            Routing.setFirstRequestParams(requests, Nil, None).flatMap { (headers, _) =>
              pulled.get.map(headers -> _)
            }
          }
          (headers, count) = result
          values = requestParams(headers)
        } yield {
          assertTrue(count == 0) &&
          assertTrue(values.isEmpty)
        }
      },
      test("pulls only the first request before the call starts") {
        for {
          pulled <- Ref.make(0)
          requests = ZStream(Request("first"), Request("second")).rechunk(1).tap(_ => pulled.update(_ + 1))
          count <- ZIO.scoped(Routing.setFirstRequestParams(requests, nameParameter, None) *> pulled.get)
        } yield {
          assertTrue(count == 1)
        }
      },
      test("fails when pulling the first request fails") {
        for {
          result <- ZIO.scoped(Routing.setFirstRequestParams(ZStream.fail(Status.INTERNAL), nameParameter, None)).either
        } yield {
          assertTrue(result.left.toOption.map(_.getCode).contains(Status.Code.INTERNAL))
        }
      },
      test("fails when the first request does not arrive before the deadline, measured in real time") {
        val deadline = Some(Deadline.after(100, TimeUnit.MILLISECONDS))
        for {
          result <- ZIO.scoped(Routing.setFirstRequestParams(ZStream.never, nameParameter, deadline)).either
        } yield {
          assertTrue(result.left.toOption.map(_.getCode).contains(Status.Code.DEADLINE_EXCEEDED))
        }
      },
      test("fails without pulling requests when the deadline has already expired") {
        for {
          pulled <- Ref.make(false)
          requests = ZStream(Request("first")).tap(_ => pulled.set(true))
          deadline = Some(Deadline.after(-1, TimeUnit.MILLISECONDS))
          result <- ZIO.scoped(Routing.setFirstRequestParams(requests, nameParameter, deadline)).either
          wasPulled <- pulled.get
        } yield {
          assertTrue(result.left.toOption.map(_.getCode).contains(Status.Code.DEADLINE_EXCEEDED)) &&
          assertTrue(!wasPulled)
        }
      },
      test("sets the header when the first request arrives before the deadline") {
        val deadline = Some(Deadline.after(1, TimeUnit.MINUTES))
        for {
          result <- ZIO.scoped {
            Routing.setFirstRequestParams(ZStream(Request("first")), nameParameter, deadline).flatMap { (headers, stream) =>
              stream.runCollect.map(headers -> _)
            }
          }
          (headers, sent) = result
          values = requestParams(headers)
        } yield {
          assertTrue(values == List("name=first")) &&
          assertTrue(sent == Chunk(Request("first")))
        }
      },
      test("does not wait out the deadline once the first request arrives in an uninterruptible region") {
        val deadline = Some(Deadline.after(1, TimeUnit.MINUTES))
        for {
          exit <- runUninterruptible {
            ZIO.scoped {
              Routing.setFirstRequestParams(ZStream(Request("first")), nameParameter, deadline).flatMap { (headers, stream) =>
                stream.runCollect.map(requestParams(headers) -> _)
              }
            }
          }
        } yield {
          assertTrue(exit == Exit.succeed(List("name=first") -> Chunk(Request("first"))))
        }
      },
      test("does not interrupt pulling the first request when the deadline passes in an uninterruptible region") {
        for {
          arrived <- Ref.make(false)
          requests = ZStream.fromZIO(ZIO.sleep(500.millis) *> arrived.set(true).as(Request("first")))
          deadline = Some(Deadline.after(100, TimeUnit.MILLISECONDS))
          exit <- runUninterruptible(ZIO.scoped(Routing.setFirstRequestParams(requests, nameParameter, deadline)))
          requestArrived <- arrived.get
        } yield {
          assertTrue(exit.causeOption.flatMap(_.failureOption).map(_.getCode).contains(Status.Code.DEADLINE_EXCEEDED)) &&
          assertTrue(requestArrived)
        }
      },
      test("releases the requests when they end, before the scope closes") {
        for {
          released <- Ref.make(false)
          requests = ZStream(Request("first"), Request("second")).ensuring(released.set(true))
          releasedBeforeClose <- ZIO.scoped(
            Routing.setFirstRequestParams(requests, nameParameter, None).flatMap(_._2.runDrain) *>
              released.get,
          )
        } yield {
          assertTrue(releasedBeforeClose)
        }
      },
      test("releases the requests when the scope closes if they are not run") {
        for {
          released <- Ref.make(false)
          requests = ZStream(Request("first"), Request("second")).ensuring(released.set(true))
          _ <- ZIO.scoped(Routing.setFirstRequestParams(requests, nameParameter, None))
          releasedAfterClose <- released.get
        } yield {
          assertTrue(releasedAfterClose)
        }
      },
      test("releases the requests with their own failure") {
        for {
          released <- Promise.make[Nothing, Exit[Any, Any]]
          requests = releasedWith(released, ZStream(Request("first")) ++ ZStream.fail(Status.ABORTED))
          _ <- ZIO.scoped(Routing.setFirstRequestParams(requests, nameParameter, None).flatMap(_._2.runDrain)).exit
          exit <- released.await
        } yield {
          assertTrue(exit.causeOption.flatMap(_.failureOption).contains(Status.ABORTED))
        }
      },
      test("releases the requests with the failure of their consumer") {
        for {
          released <- Promise.make[Nothing, Exit[Any, Any]]
          requests = releasedWith(released, ZStream(Request("first"), Request("second")))
          _ <- ZIO.scoped {
            Routing.setFirstRequestParams(requests, nameParameter, None).flatMap(_._2.runForeach(_ => ZIO.fail(Status.INTERNAL)))
          }.exit
          exit <- released.await
        } yield {
          assertTrue(exit.causeOption.flatMap(_.failureOption).contains(Status.INTERNAL))
        }
      },
      test("releases the requests as interrupted when their consumer is interrupted") {
        for {
          released <- Promise.make[Nothing, Exit[Any, Any]]
          requests = releasedWith(released, ZStream(Request("first"), Request("second")))
          running <- Promise.make[Nothing, Unit]
          fiber <- ZIO.scoped {
            Routing.setFirstRequestParams(requests, nameParameter, None).flatMap(_._2.runForeach(_ => running.succeed(()) *> ZIO.never))
          }.fork
          _ <- running.await
          _ <- fiber.interrupt
          exit <- released.await
        } yield {
          assertTrue(exit.isInterrupted)
        }
      },
    ),
  ) @@ TestAspect.timeout(15.seconds)

  // `requests`, recording in `released` the `Exit` their finaliser runs with
  private def releasedWith[A](released: Promise[Nothing, Exit[Any, Any]], requests: ZStream[Any, Status, A]) = {
    ZStream.acquireReleaseExitWith(ZIO.unit)((_, exit) => released.succeed(exit)) *> requests
  }

  private def requestParams(headers: Metadata) = {
    Option(headers.getAll(Routing.RequestParamsKey)).fold(List.empty[String])(_.asScala.toList)
  }
}
