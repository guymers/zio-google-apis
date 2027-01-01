package zga.common

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.InvalidProtocolBufferException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import zga.codectest.ClosedEnums
import zga.codectest.Color
import zga.codectest.Interleaved
import zga.codectest.Large
import zga.codectest.Names
import zga.codectest.Node
import zga.codectest.Optionals
import zga.codectest.Repeated
import zga.codectest.Scalars
import zga.codectest.Sparse
import zga.codectest.Sparses
import zga.codectest.Unpacked
import zga.common.Selection.*
import zio.Chunk
import zio.test.Gen
import zio.test.ZIOSpecDefault
import zio.test.assertTrue
import zio.test.check

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import scala.compiletime.testing.typeCheckErrors
import scala.util.Try

object SelectionTest extends ZIOSpecDefault {

  private val scalars = Scalars(
    int32Value = -1,
    int64Value = Long.MinValue,
    uint32Value = -2,
    uint64Value = -3L,
    sint32Value = -4,
    sint64Value = -5L,
    fixed32Value = -6,
    fixed64Value = -7L,
    sfixed32Value = -8,
    sfixed64Value = -9L,
    floatValue = 1.5f,
    doubleValue = 2.5d,
    boolValue = true,
    stringValue = "value",
    bytesValue = ByteString.copyFromUtf8("bytes"),
  )

  private val scalarsSelection = Selection[Scalars] { m =>
    Scalars(
      int32Value = m.int32Value,
      int64Value = m.int64Value,
      uint32Value = m.uint32Value,
      uint64Value = m.uint64Value,
      sint32Value = m.sint32Value,
      sint64Value = m.sint64Value,
      fixed32Value = m.fixed32Value,
      fixed64Value = m.fixed64Value,
      sfixed32Value = m.sfixed32Value,
      sfixed64Value = m.sfixed64Value,
      floatValue = m.floatValue,
      doubleValue = m.doubleValue,
      boolValue = m.boolValue,
      stringValue = m.stringValue,
      bytesValue = m.bytesValue,
    )
  }

  override val spec = suite("Selection")(
    suite("decoding")(
      test("reads all scalar types and their defaults") {
        assertTrue(read(scalarsSelection, scalars) == scalars) &&
        assertTrue(read(scalarsSelection, Scalars()) == Scalars())
      },
      test("distinguishes absent optional fields from explicitly set defaults") {
        val selection = Selection[Optionals](m => (m.count, m.name, m.color))
        val value = Optionals(count = Some(0), name = Some(""), color = Some(Color.COLOR_UNSPECIFIED))
        assertTrue(read(selection, value) == (Some(0), Some(""), Some(Color.COLOR_UNSPECIFIED))) &&
        assertTrue(read(selection, Optionals()) == (None, None, None))
      },
      test("preserves unknown open enum numbers") {
        val selection = Selection[Sparses](m => (m.single, m.many))
        val value = Sparses(single = Sparse.fromValue(99), many = Chunk(Sparse.NEGATIVE, Sparse.TEN, Sparse.fromValue(100)))
        assertTrue(read(selection, value) == (Sparse.fromValue(99), Chunk(Sparse.NEGATIVE, Sparse.TEN, Sparse.fromValue(100)))) &&
        assertTrue(read(selection, Sparses()) == (Sparse.SPARSE_UNSPECIFIED, Chunk.empty))
      },
      test("accepts packed and unpacked values regardless of the declared encoding") {
        val packed = Repeated(
          ints = Chunk(1, -2),
          zigzags = Chunk(-3L, 4L),
          fixeds = Chunk(5, 6),
          doubles = Chunk(1.5d),
          bools = Chunk(true, false),
          strings = Chunk("a", ""),
          colors = Chunk(Color.RED, Color.GREEN),
          messages = Chunk(scalars, Scalars()),
        )
        val unpacked = Unpacked(
          ints = packed.ints,
          zigzags = packed.zigzags,
          fixeds = packed.fixeds,
          doubles = packed.doubles,
          bools = packed.bools,
          strings = packed.strings,
        )
        val fromPacked = Selection[Repeated](m => Repeated(m.ints, m.zigzags, m.fixeds, m.doubles, m.bools, m.strings, m.colors, m.messages))
        val fromUnpacked = Selection[Unpacked](m => (m.ints, m.zigzags, m.fixeds, m.doubles, m.bools, m.strings))
        val packedBytes = MessageCodec[Repeated].toByteArray(packed)
        val unpackedBytes = MessageCodec[Unpacked].toByteArray(unpacked)
        val expected = (packed.ints, packed.zigzags, packed.fixeds, packed.doubles, packed.bools, packed.strings)
        assertTrue(read(fromPacked, packed) == packed) &&
        assertTrue(read(fromPacked, Repeated()) == Repeated()) &&
        assertTrue(read(fromUnpacked, unpacked) == expected) &&
        assertTrue(fromUnpacked.parseFrom(packedBytes) == expected) &&
        assertTrue(fromPacked.parseFrom(unpackedBytes) == packed.copy(colors = Chunk.empty, messages = Chunk.empty))
      },
      test("preserves element order across mixed packed and unpacked occurrences") {
        val before = MessageCodec[Unpacked].toByteArray(Unpacked(ints = Chunk(1)))
        val middle = MessageCodec[Repeated].toByteArray(Repeated(ints = Chunk(2, 3)))
        val after = MessageCodec[Unpacked].toByteArray(Unpacked(ints = Chunk(4)))
        assertTrue(Selection[Repeated](_.ints).parseFrom(before ++ middle ++ after) == Chunk(1, 2, 3, 4))
      },
      test("skips unselected payloads, unknown tags and fields with the wrong wire type") {
        val bytes = write { out =>
          out.writeBytes(14, ByteString.copyFrom(Array(0xff.toByte)))
          out.writeInt64(100, 42L)
          out.writeInt32(1, 7)
          out.writeFixed32(1, 8)
          out.writeBool(13, true)
        }
        val selection = Selection[Scalars](m => (m.int32Value, m.boolValue))
        assertTrue(selection.parseFrom(bytes) == (7, true))
      },
      test("distinguishes a missing child from a child with an empty repeated field") {
        val selection = Selection[Node](m => (m.name, m.child.?.number, m.child.?.child.?.name, m.child.?.packed))
        val value = Node(name = Some("a"), child = Some(Node(number = Some(1), packed = Chunk(2, 3), child = Some(Node(name = Some("c"))))))
        assertTrue(read(selection, value) == (Some("a"), Some(1), Some("c"), Some(Chunk(2, 3)))) &&
        assertTrue(read(selection, Node()) == (None, None, None, None)) &&
        assertTrue(read(selection, Node(child = Some(Node()))) == (None, None, None, Some(Chunk.empty)))
      },
      test("decodes optional and repeated messages in full") {
        val selection = Selection[Node](m => (m.child, m.children))
        val child = Node(name = Some("child"))
        assertTrue(read(selection, Node(child = Some(child), children = Chunk(child, Node()))) == (Some(child), Chunk(child, Node())))
      },
      test("lists every path of a whole oneof and returns only its active member") {
        val selection = Selection[Names](_.choice)
        val choice = Names.Choice.Choice4Name("a")
        assertTrue(selection.fieldPaths == List("choice_4_name", "plain_name")) &&
        assertTrue(read(selection, Names(choice = Some(choice))) == Some(choice)) &&
        assertTrue(read(selection, Names()) == None)
      },
      test("returns only the active oneof member alongside unrelated fields") {
        val selection = Selection[Interleaved] { m =>
          (m.choice.when[Interleaved.Choice.First], m.second, m.choice.when[Interleaved.Choice.Third].?.value.stringValue)
        }
        val first = Interleaved(choice = Some(Interleaved.Choice.First("")), second = 2)
        val third = Interleaved(choice = Some(Interleaved.Choice.Third(scalars)), second = 2)
        assertTrue(selection.fieldPaths == List("first", "second", "third.string_value")) &&
        assertTrue(read(selection, first) == (Some(Interleaved.Choice.First("")), 2, None)) &&
        assertTrue(read(selection, third) == (None, 2, Some("value")))
      },
      test("distinguishes an absent oneof from a message with a default string") {
        import Interleaved.Choice.Third
        val text: Selection[Interleaved, Option[String]] = Selection[Interleaved](_.choice.when[Third].?.value.stringValue)
        val empty = Interleaved(choice = Some(Third(Scalars())))
        assertTrue(read(text, Interleaved()) == None, read(text, empty) == Some(""))
      },
      test("merges oneof messages until another member replaces them") {
        import Interleaved.Choice.First
        import Interleaved.Choice.Third
        val codec = MessageCodec[Interleaved]
        val first = codec.toByteArray(Interleaved(choice = Some(First("first"))))
        val third = codec.toByteArray(Interleaved(choice = Some(Third(Scalars(stringValue = "third")))))
        val otherThird = codec.toByteArray(Interleaved(choice = Some(Third(Scalars(int32Value = 1)))))
        val second = codec.toByteArray(Interleaved(second = 2))

        val both = Selection[Interleaved](m => (m.choice.when[First], m.choice.when[Third]))
        val onlyFirst = Selection[Interleaved](_.choice.when[First])
        val nested = Selection[Interleaved](m => (m.choice.when[Third].?.value.stringValue, m.choice.when[Third].?.value.int32Value))
        val payloads = List(
          first ++ third,
          third ++ first,
          first ++ second,
          first ++ third ++ first,
          third ++ otherThird,
          third ++ first ++ otherThird,
        )
        val results = payloads.map { bytes =>
          val choice = codec.parseFrom(bytes).choice
          val expectedFirst = choice.collect { case member: First => member }
          val expectedThird = choice.collect { case member: Third => member }
          val expectedNested = expectedThird.map(_.value)
          (both.parseFrom(bytes), onlyFirst.parseFrom(bytes), nested.parseFrom(bytes)) ->
            ((expectedFirst, expectedThird), expectedFirst, (expectedNested.map(_.stringValue), expectedNested.map(_.int32Value)))
        }
        assertTrue(results.map(_._1) == results.map(_._2))
      },
      test("clears a selected oneof member only for known closed enum numbers") {
        import ClosedEnums.Choice.ChoiceName
        val codec = MessageCodec[ClosedEnums]
        val selection = Selection[ClosedEnums](_.choice.when[ChoiceName])
        val name = codec.toByteArray(ClosedEnums(choice = Some(ChoiceName("a"))))
        val results = List(0, 1, 99, -1).map { number =>
          val bytes = name ++ write(_.writeEnum(5, number))
          selection.parseFrom(bytes) -> codec.parseFrom(bytes).choice.collect { case member: ChoiceName => member }
        }
        assertTrue(results.map(_._1) == results.map(_._2)) &&
        assertTrue(results.map(_._1) == List(None, None, Some(ChoiceName("a")), Some(ChoiceName("a"))))
      },
      test("decodes the entire message selected by .when") {
        val selection = Selection[Interleaved](_.choice.when[Interleaved.Choice.Third].map(_.value))
        assertTrue(read(selection, Interleaved(choice = Some(Interleaved.Choice.Third(scalars)))) == Some(scalars))
      },
      test("reads fields and oneof members exported from a split message") {
        val selection = Selection[Large](m => (m.d1, m.d128, m.count, m.choice.when[Large.Choice.Name]))
        val value = MessageCodec[Large].parseFrom(
          zga.codectest.LargeJava.Large.newBuilder.setD1(1d).setD2(2d).setD128(128d).setCount(3L).setName("name").build.toByteArray,
        )
        assertTrue(selection.fieldPaths == List("d1", "d128", "count", "name")) &&
        assertTrue(read(selection, value) == (1d, 128d, 3L, Some(Large.Choice.Name("name"))))
      },
      test("applies .as to optional and repeated messages") {
        val name = Selection[Node](_.name.getOrElse("none"))
        val selection = Selection[Node](m => (m.child.as(name), m.children.as(name)))
        val value = Node(child = Some(Node()), children = Chunk(Node(name = Some("a")), Node(number = Some(1)), Node(name = Some("b"))))
        assertTrue(read(selection, value) == (Some("none"), Chunk("a", "none", "b"))) &&
        assertTrue(read(selection, Node()) == (None, Chunk.empty))
      },
      test("distinguishes missing parents from empty repeated messages selected with .as") {
        val name = Selection[Node](_.name)
        val selection = Selection[Node](_.child.?.children.as(name))
        val child = Node(children = Chunk(Node(), Node(name = Some("a"))))
        assertTrue(read(selection, Node()) == None) &&
        assertTrue(read(selection, Node(child = Some(Node()))) == Some(Chunk.empty)) &&
        assertTrue(read(selection, Node(child = Some(child))) == Some(Chunk(None, Some("a"))))
      },
      test("expands nested field paths up to the first repeated field") {
        val name = Selection[Node](_.name)
        val child = Selection[Node](m => (m.number, m.children.as(name)))
        val selection = Selection[Node](m => (m.real, m.child.?.child.as(child)))
        assertTrue(selection.fieldPaths == List("real", "child.child.number", "child.child.children"))
      },
      test("merges singular messages and keeps the last value of each scalar") {
        val codec = MessageCodec[Node]
        val bytes = codec.toByteArray(Node(child = Some(Node(name = Some("a"), number = Some(1))))) ++
          codec.toByteArray(Node(child = Some(Node(name = Some("b"), real = Some(2d)))))
        val fields = Selection[Node](m => (m.child.?.name, m.child.?.number, m.child.?.real))
        val whole = Selection[Node](_.child)
        assertTrue(fields.parseFrom(bytes) == (Some("b"), Some(1), Some(2d))) &&
        assertTrue(whole.parseFrom(bytes) == codec.parseFrom(bytes).child)
      },
      test("merges fields and appends repeated values before applying .as") {
        val codec = MessageCodec[Node]
        def child(node: Node) = codec.toByteArray(Node(child = Some(node)))
        val bytes = child(Node(name = Some("a"), packed = Chunk(1), child = Some(Node(name = Some("b"))))) ++
          child(Node(number = Some(1), packed = Chunk(2), child = Some(Node(number = Some(2)))))

        val leaf = Selection[Node](m => (m.name, m.number))
        val nested = Selection[Node](m => (m.name, m.number, m.packed, m.child.as(leaf)))
        val selection = Selection[Node](_.child.as(nested))
        assertTrue(selection.parseFrom(bytes) == Some((Some("a"), Some(1), Chunk(1, 2), Some((Some("b"), Some(2))))))
      },
      test("replaces invalid UTF-8 in proto2 strings and rejects it in proto3 strings") {
        val invalid = ByteString.copyFrom(Array(0xff.toByte))
        val proto2 = write(_.writeBytes(1, invalid))
        val proto3 = write(_.writeBytes(14, invalid))
        val proto3Repeated = write(_.writeBytes(6, invalid))
        val proto3Member = write(_.writeBytes(1, invalid))
        def fails(result: => Any) = Try(result).failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException])
        assertTrue(Selection[Node](_.name).parseFrom(proto2) == MessageCodec[Node].parseFrom(proto2).name) &&
        assertTrue(Selection[Node](_.name).parseFrom(proto2) == Some("\uFFFD")) &&
        assertTrue(fails(Selection[Scalars](_.stringValue).parseFrom(proto3))) &&
        assertTrue(fails(Selection[Repeated](_.strings).parseFrom(proto3Repeated))) &&
        assertTrue(fails(Selection[Interleaved](_.choice.when[Interleaved.Choice.First]).parseFrom(proto3Member)))
      },
      test("reads fields in descending tag order") {
        val codec = MessageCodec[Optionals]
        val bytes = codec.toByteArray(Optionals(color = Some(Color.RED))) ++ codec.toByteArray(Optionals(count = Some(1)))
        assertTrue(Selection[Optionals](m => (m.count, m.color)).parseFrom(bytes) == (Some(1), Some(Color.RED)))
      },
    ),
    suite("merging concatenated messages")(
      test("matches the generated codec for nested optional and repeated fields") {
        val leaf = Selection[Node](m => (m.name, m.number, m.unpacked, m.packed))
        val selection = Selection[Node] { m =>
          (
            m.name,
            m.unsigned,
            m.child.?.name,
            m.child.?.packed,
            m.child.?.data,
            m.child.?.child.as(leaf),
            m.child.?.children.as(leaf),
            m.children,
          )
        }
        def expectedLeaf(m: Node) = (m.name, m.number, m.unpacked, m.packed)
        check(messages(node(depth = 3))) { bytes =>
          val m = MessageCodec[Node].parseFrom(bytes)
          val expected = (
            m.name,
            m.unsigned,
            m.child.flatMap(_.name),
            m.child.map(_.packed),
            m.child.flatMap(_.data),
            m.child.flatMap(_.child).map(expectedLeaf),
            m.child.map(_.children.map(expectedLeaf)),
            m.children,
          )
          assertTrue(selection.parseFrom(bytes) == expected)
        }
      },
      test("matches the generated codec when .as selects whole child messages") {
        val leaf = Selection[Node](m => (m.name, m.children))
        val selection = Selection[Node](_.child.as(leaf))
        check(messages(node(depth = 3))) { bytes =>
          assertTrue(selection.parseFrom(bytes) == MessageCodec[Node].parseFrom(bytes).child.map(m => (m.name, m.children)))
        }
      },
      test("matches the generated codec for whole oneofs, individual members and nested fields") {
        import Interleaved.Choice.First
        import Interleaved.Choice.Third
        val both = Selection[Interleaved](m => (m.choice.when[First], m.second, m.choice.when[Third]))
        val whole = Selection[Interleaved](_.choice)
        val nested = Selection[Interleaved](m => (m.choice.when[Third].?.value.stringValue, m.choice.when[Third].?.value.int32Value))
        val message = Gen.oneOf(
          Gen.string.map(value => Interleaved(choice = Some(First(value)))),
          Gen.int.map(value => Interleaved(choice = Some(Third(Scalars(int32Value = value))))),
          Gen.string.map(value => Interleaved(choice = Some(Third(Scalars(stringValue = value))))),
          Gen.int.map(value => Interleaved(second = value)),
        )
        check(messages(message)) { bytes =>
          val m = MessageCodec[Interleaved].parseFrom(bytes)
          val first = m.choice.collect { case member: First => member }
          val third = m.choice.collect { case member: Third => member }
          val value = third.map(_.value)
          assertTrue(whole.parseFrom(bytes) == m.choice) &&
          assertTrue(both.parseFrom(bytes) == (first, m.second, third)) &&
          assertTrue(nested.parseFrom(bytes) == (value.map(_.stringValue), value.map(_.int32Value)))
        }
      },
    ),
    test("evaluates the selection body for each decoded message") {
      val selection = Selection[Optionals] { m =>
        val name = m.name.map(_.toUpperCase)
        List(1, 2).map(i => m.count.getOrElse(0) * i).mkString(name.getOrElse(""), ",", "")
      }
      assertTrue(read(selection, Optionals(count = Some(3), name = Some("a"))) == "A3,6") &&
      assertTrue(read(selection, Optionals()) == "0,0")
    },
    test("applies .as to the first element even if the next one is truncated") {
      val names = scala.collection.mutable.ListBuffer.empty[Option[String]]
      val name = Selection[Node] { m =>
        val value = m.name
        names += value
        value
      }
      val selection = Selection[Node](_.children.as(name))
      val bytes = MessageCodec[Node].toByteArray(Node(children = Chunk(Node(name = Some("a")), Node(name = Some("b")))))
      val result = Try(selection.parseFrom(bytes.dropRight(1)))
      assertTrue(result.failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException])) &&
      assertTrue(names.toList == List(Some("a")))
    },
    test("constructs a nested selection once and reuses it across parses") {
      var builds = 0
      def nested = {
        builds += 1
        Selection[Node](_.number)
      }
      val selection = Selection[Node](_.child.as(nested))
      val first = read(selection, Node(child = Some(Node(number = Some(1)))))
      val second = read(selection, Node(child = Some(Node())))
      assertTrue(builds == 1, first == Some(Some(1)), second == Some(None))
    },
    test("allows a nested selection to capture values defined outside the lambda") {
      val prefix = "name: "
      val selection = Selection[Node] { m =>
        val children = m.children.as(Selection[Node] { child =>
          val number = child.number.map(value => value + 1)
          val name = child.name match {
            case Some(value) => Some(prefix + value)
            case None => None
          }
          (name, number)
        })
        children.map((name, number) => s"${name.getOrElse("")} ${number.getOrElse(0)}")
      }
      assertTrue(read(selection, Node(children = Chunk(Node(name = Some("a"), number = Some(1)), Node()))) == Chunk("name: a 2", " 0"))
    },
    test("supports selected fields as stable identifiers in patterns") {
      val selection = Selection[Scalars] { m =>
        "value" match {
          case m.stringValue => m.int32Value
          case _ => 0
        }
      }
      val nested = Selection[Node] { m =>
        List(Option("a"), None).map {
          case m.name => 1
          case _ => 2
        }
      }
      assertTrue(selection.fieldPaths == List("string_value", "int32_value")) &&
      assertTrue(read(selection, scalars) == -1) &&
      assertTrue(read(selection, Scalars(int32Value = 1)) == 0) &&
      assertTrue(read(nested, Node(name = Some("a"))) == List(1, 2)) &&
      assertTrue(read(nested, Node()) == List(2, 1))
    },
    test("lists a field path once when the same field is used twice") {
      val selection = Selection[Scalars](m => (m.int32Value, m.int32Value + 1))
      assertTrue(selection.fieldPaths == List("int32_value")) &&
      assertTrue(read(selection, scalars) == (-1, 0))
    },
    test("supports inline methods as receivers of .?") {
      inline def child(inline n: Node): Option[Node] = n.child
      val selection = Selection[Node](m => child(m).?.name)
      assertTrue(selection.fieldPaths == List("child.name")) &&
      assertTrue(read(selection, Node(child = Some(Node(name = Some("a"))))) == Some("a")) &&
      assertTrue(read(selection, Node()) == None)
    },
    test("preserves a field's type when its first use is widened") {
      val selection = Selection[Scalars](m => ((m.int32Value: Any), m.int32Value + 1))
      assertTrue(selection.fieldPaths == List("int32_value")) &&
      assertTrue(read(selection, scalars) == (-1, 0))
    },
    test("accepts a type alias in .when") {
      type First = Interleaved.Choice.First
      val selection = Selection[Interleaved](_.choice.when[First])
      val first = Interleaved.Choice.First("value")
      assertTrue(selection.fieldPaths == List("first")) &&
      assertTrue(read(selection, Interleaved(choice = Some(first))) == Some(first))
    },
    test("shares the same nested path for a oneof member and its alias") {
      type Payload = Interleaved.Choice.Third
      val selection = Selection[Interleaved] { m =>
        ((m.choice.when[Payload].?.value.int32Value: Any), m.choice.when[Interleaved.Choice.Third].?.value.int32Value.map(_ + 1))
      }
      val message = Interleaved(choice = Some(Interleaved.Choice.Third(scalars)))
      assertTrue(selection.fieldPaths == List("third.int32_value")) &&
      assertTrue(read(selection, message) == (Some(-1), Some(0)))
    },
    test("allows a local val to reuse the result of .as") {
      val name = Selection[Node](_.name)
      val selection = Selection[Node] { m =>
        val child = m.child.as(name)
        (child, child.isDefined)
      }
      assertTrue(read(selection, Node(child = Some(Node(name = Some("a"))))) == (Some(Some("a")), true))
    },
    test("preserves annotated proto names for fields and oneof members") {
      val selection = Selection[Names] { m =>
        (m.version4Name, m.choice.when[Names.Choice.Choice4Name], m.choice.when[Names.Choice.PlainName])
      }
      assertTrue(selection.fieldPaths == List("version_4_name", "choice_4_name", "plain_name"))
    },
    suite("gRPC marshaller")(
      test("applies the selection to empty and nonempty streams") {
        val marshaller = Selection[Optionals](_.count.getOrElse(-1)).marshaller
        val codec = MessageCodec.marshaller[Optionals]
        val bytes = MessageCodec[Optionals].toByteArray(Optionals(count = Some(0)))
        assertTrue(marshaller.parse(codec.stream(Optionals())) == -1) &&
        assertTrue(marshaller.parse(codec.stream(Optionals(count = Some(1)))) == 1) &&
        assertTrue(marshaller.parse(new ByteArrayInputStream(bytes)) == 0)
      },
      test("reports malformed protobuf input as INTERNAL") {
        val marshaller = Selection[Node](_.name).marshaller
        val bytes = MessageCodec[Node].toByteArray(Node(name = Some("a"))).dropRight(1)
        val error = Try(marshaller.parse(new ByteArrayInputStream(bytes))).failed.toOption
        assertTrue(error.collect { case e: StatusRuntimeException => e.getStatus.getCode } == Some(Status.Code.INTERNAL))
      },
      test("rejects attempts to serialize a selection result") {
        val marshaller = Selection[Scalars](_.int32Value).marshaller
        assertTrue(Try(marshaller.stream(1)).failed.toOption.exists(_.isInstanceOf[UnsupportedOperationException]))
      },
    ),
    suite("malformed input")(
      test("rejects an incomplete packed fixed-width element") {
        val bytes = write(_.writeByteArray(3, Array[Byte](1, 2, 3)))
        val result = Try(Selection[Repeated](_.fixeds).parseFrom(bytes))
        assertTrue(result.failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException]))
      },
      test("rejects an unexpected end-group tag after a selected field") {
        val bytes = write { out =>
          out.writeInt32(1, 42)
          out.writeTag(2, com.google.protobuf.WireFormat.WIRETYPE_END_GROUP)
        }
        val result = Try(Selection[Scalars](_.int32Value).parseFrom(bytes))
        assertTrue(result.failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException]))
      },
      test("rejects a truncated length-delimited field") {
        val bytes = MessageCodec[Scalars].toByteArray(scalars)
        val result = Try(scalarsSelection.parseFrom(bytes.dropRight(1)))
        assertTrue(result.failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException]))
      },
      test("rejects messages beyond the recursion limit") {
        val nested = (1 to 200).foldLeft(Array.emptyByteArray) { (bytes, _) =>
          write(_.writeByteArray(10, bytes))
        }
        val result = Try(Selection[Node](_.child).parseFrom(nested))
        assertTrue(result.failed.toOption.exists(_.isInstanceOf[InvalidProtocolBufferException]))
      },
    ),
    suite("compile-time errors")(
      test("rejects a lambda that selects no fields") {
        assertTrue(typeCheckErrors("Selection[Scalars](_ => 1)").exists(_.message.contains("no fields are selected")))
      },
      test("rejects returning the root message or calling a method on it") {
        assertTrue(typeCheckErrors("Selection[Scalars](m => m)").exists(_.message.contains("only be used to select fields"))) &&
        assertTrue(typeCheckErrors("Selection[Scalars](m => m.toString)").exists(_.message.contains("only be used to select fields")))
      },
      test("rejects an unknown field after .?") {
        assertTrue(typeCheckErrors("Selection[Node](_.child.?.missing)").exists(_.message.contains("has no field named")))
      },
      test("rejects .?.value on a scalar oneof member") {
        val errors = typeCheckErrors("Selection[Interleaved](_.choice.when[Interleaved.Choice.First].?.value)")
        assertTrue(errors.exists(_.message.contains("select the member itself")))
      },
      test("rejects selecting both a message and one of its fields") {
        assertTrue(typeCheckErrors("Selection[Node](m => (m.child, m.child.?.name))").exists(_.message.contains("overlap")))
      },
      test("rejects selecting a field again when either access uses .as") {
        val twoSelections = typeCheckErrors("""
          val name = Selection[Node](_.name)
          val number = Selection[Node](_.number)
          Selection[Node](m => (m.child.as(name), m.child.as(number)))
        """)
        val asThenWhole = typeCheckErrors("""
          val name = Selection[Node](_.name)
          Selection[Node](m => (m.children.as(name), m.children))
        """)
        val wholeThenAs = typeCheckErrors("""
          val name = Selection[Node](_.name)
          Selection[Node](m => (m.children, m.children.as(name)))
        """)
        assertTrue(twoSelections.exists(_.message.contains("'child' is read with `.as`"))) &&
        assertTrue(asThenWhole.exists(_.message.contains("'children' is read with `.as`"))) &&
        assertTrue(wholeThenAs.exists(_.message.contains("'children' is read with `.as`")))
      },
      test("rejects nested selections that capture the outer message or local values") {
        val local = typeCheckErrors("""
          Selection[Node] { m =>
            val name = Selection[Node](_.name)
            m.child.as(name)
          }
        """)
        val localValue = typeCheckErrors("""
          Selection[Node] { m =>
            val prefix = "a"
            m.child.as(Selection[Node](_.name.map(prefix + _)))
          }
        """)
        val message = typeCheckErrors("Selection[Node](m => m.child.as(Selection[Node](child => (child.name, m.number))))")
        assertTrue(local.exists(_.message.contains("define 'name' outside of the function"))) &&
        assertTrue(localValue.exists(_.message.contains("define 'prefix' outside of the function"))) &&
        assertTrue(message.exists(_.message.contains("cannot use the message 'm'")))
      },
      suite("captures in nested selections") {
        def rejectsCapture(binding: String, errors: List[scala.compiletime.testing.Error]): zio.test.Spec[Any, Nothing] =
          test(s"rejects $binding") {
            val messages = errors.map(_.message)
            val expected = "define 'bound' outside of the function"
            assertTrue(messages.count(_.contains(expected)) == 1) ?? s"Compiler messages: $messages"
          }

        List(
          rejectsCapture(
            "a pattern variable",
            typeCheckErrors("""
              Selection[Node] { m =>
                m.name match {
                  case Some(bound) => m.child.as(Selection[Node](_.name.map(bound + _)))
                  case None => None
                }
              }
            """),
          ),
          rejectsCapture(
            "a pattern alias",
            typeCheckErrors("""
              Selection[Node] { m =>
                m.name match { case bound @ Some(_) => m.child.as(Selection[Node](c => (c.name, bound))); case _ => None }
              }
            """),
          ),
          rejectsCapture(
            "a destructured tuple element",
            typeCheckErrors("""
              Selection[Node] { m =>
                val (bound, _) = (m.name, 1)
                m.child.as(Selection[Node](c => (c.name, bound)))
              }
            """),
          ),
          rejectsCapture(
            "a lambda parameter",
            typeCheckErrors("""
              Selection[Node](m => List(1).map(bound => m.child.as(Selection[Node](c => (c.name, bound)))))
            """),
          ),
          rejectsCapture(
            "a for-comprehension variable",
            typeCheckErrors("""
              Selection[Node](m => for { bound <- m.name } yield m.child.as(Selection[Node](c => (c.name, bound))))
            """),
          ),
          rejectsCapture(
            "a local method",
            typeCheckErrors("""
              Selection[Node] { m =>
                def bound(value: String) = value
                m.child.as(Selection[Node](_.name.map(bound(_))))
              }
            """),
          ),
          rejectsCapture(
            "a local class",
            typeCheckErrors("""
              Selection[Node] { m =>
                class bound(val value: Option[String])
                m.child.as(Selection[Node](c => new bound(c.name)))
              }
            """),
          ),
        )
      },
      test("rejects a path that stops at .?") {
        val errors = typeCheckErrors("Selection[Node](_.child.?)")
        assertTrue(errors.exists(_.message.contains("use `.?` only to go into a field")))
      },
      test("rejects .? on an optional scalar") {
        assertTrue(typeCheckErrors("Selection[Optionals](_.name.?)").exists(_.message.contains("can only go into a message")))
      },
      test("rejects proto2 closed enums in optional and repeated fields") {
        val optional = typeCheckErrors("Selection[ClosedEnums](_.single)")
        val repeated = typeCheckErrors("Selection[ClosedEnums](_.packed)")
        assertTrue(optional.exists(_.message.contains("is not supported"))) &&
        assertTrue(repeated.exists(_.message.contains("is not supported")))
      },
      test("rejects fields mapped to java.time enums") {
        val errors = typeCheckErrors("""
          case class Event(day: Option[java.time.DayOfWeek])
          def select(using MessageCodec[Event]) = Selection[Event](_.day)
        """)
        assertTrue(errors.exists(error => error.message.contains("DayOfWeek") && error.message.contains("is not supported")))
      },
      test("rejects map fields") {
        assertTrue(typeCheckErrors("Selection[Sparses](_.byName)").exists(_.message.contains("is not supported")))
      },
      test("requires a function literal") {
        assertTrue(typeCheckErrors("val f = (m: Scalars) => m.int32Value; Selection[Scalars](f)").exists(_.message.contains("function literal")))
      },
    ),
  )

  private def read[M, A](selection: Selection[M, A], message: M)(using codec: MessageCodec[M]) = {
    selection.parseFrom(codec.toByteArray(message))
  }

  private def messages[M](message: Gen[Any, M])(using codec: MessageCodec[M]): Gen[Any, Array[Byte]] = {
    Gen.listOfBounded(0, 5)(message).map(_.map(codec.toByteArray(_)).foldLeft(Array.emptyByteArray)(_ ++ _))
  }

  private def node(depth: Int): Gen[Any, Node] = {
    val ints = Gen.chunkOfBounded(0, 3)(Gen.int)
    val nested = if (depth == 0) Gen.const((None, Chunk.empty)) else Gen.option(node(depth - 1)) <*> Gen.chunkOfBounded(0, 2)(node(depth - 1))
    for {
      name <- Gen.option(Gen.string)
      number <- Gen.option(Gen.int)
      unsigned <- Gen.option(Gen.long)
      unpacked <- ints
      packed <- ints
      data <- Gen.option(Gen.string.map(ByteString.copyFromUtf8(_)))
      (child, children) <- nested
    } yield Node(
      name = name,
      number = number,
      unsigned = unsigned,
      unpacked = unpacked,
      packed = packed,
      data = data,
      child = child,
      children = children,
    )
  }

  private def write(f: CodedOutputStream => Unit): Array[Byte] = {
    val bytes = new ByteArrayOutputStream
    val output = CodedOutputStream.newInstance(bytes)
    f(output)
    output.flush()
    bytes.toByteArray
  }
}
