package zga.common

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.WireFormat
import zio.Chunk
import zio.ChunkBuilder

import java.io.ByteArrayOutputStream
import java.util
import scala.deriving.Mirror

/**
 * Decodes selected fields into the slots assigned by [[SelectionMacro]].
 *
 * To keep generated classes small, the reader discovers field encodings when a
 * selection is created. It asks the generated codec to encode one field at a
 * time, then inspects the tag and payload. Subsequent reads reuse the resulting
 * tree of tag lookups.
 */
private[zga] final class SelectionReader private (
  root: SelectionReader.Node,
  defaults: Array[Any],
  finishers: Array[SelectionReader.Finisher],
) {

  /**
   * Protobuf merges multiple occurrences of a singular message. Reusing
   * `previous` preserves fields omitted from later occurrences.
   */
  def read(reader: ProtoReader, previous: Array[Any] | Null): Array[Any] = {
    val slots = if (previous == null) defaults.clone() else previous
    root.read(reader, slots)
    slots
  }

  /**
   * Builds repeated collections and nested results after all occurrences have
   * merged. Until then, later occurrences can still change their values.
   */
  def finish(slots: Array[Any]): Array[Any] = {
    var i = 0
    while (i < finishers.length) {
      val finisher = finishers(i)
      slots(finisher.slot) = finisher.finish(slots(finisher.slot))
      i += 1
    }
    slots
  }
}

private[zga] object SelectionReader {

  final class Field(val steps: List[Step], val kind: Kind) {

    /**
     * Paths stop at repeated fields because a protobuf `FieldMask` only allows
     * a repeated field at the end of a path.
     */
    def paths: List[String] = kind match {
      case Kind.Repeated(_) => List(path)
      case _ => kind.valueType.selection.fold(List(path))(_.fieldPaths.map(field => s"$path.$field"))
    }

    // A missing parent must yield None even when the field has a valid
    // default such as zero or an empty collection.
    private val needsPresence = kind match {
      case Kind.Plain(_) | Kind.Repeated(_) => steps.tail.nonEmpty
      case Kind.Optional(_) | Kind.Member(_, _) => false
    }

    def default: Any = if (needsPresence) Absent else kind.initial(steps.last)

    def finisher(slot: Int): Option[Finisher] = {
      val convert = kind.finish
      if (!needsPresence) convert.map(Finisher(slot, _))
      else {
        val finish = convert.getOrElse(identity[Any])
        Some(Finisher(slot, value => if (value.asInstanceOf[AnyRef] eq Absent) None else Some(finish(value))))
      }
    }

    private def path = steps.map(_.name).mkString(".")
  }

  final class Finisher(val slot: Int, val finish: Any => Any)

  /**
   * The reader encodes `value` to discover the member's tag. For closed enums,
   * `isKnown` prevents an unknown number from clearing the active oneof member.
   */
  final class OneofMember(val name: String, val value: Oneof, val isKnown: Option[Int => Boolean])

  /**
   * One field along a selected path.
   *
   * @param position
   *   Constructor mirrors and parameter indices from the enclosing message to
   *   the field. A message split into parts requires multiple steps.
   * @param member
   *   For a oneof member, the mirror that wraps its value and the index of the
   *   oneof in the reader's member table.
   */
  final class Step(
    val name: String,
    codec: MessageCodec[?],
    position: List[(Mirror.Product, Int)],
    val member: Option[(Mirror.Product, Int)],
  ) {
    val message = codec.asInstanceOf[MessageCodec[Any]]

    def default: Any = position.foldLeft(message.defaultValue) { case (value, (_, index)) =>
      value.asInstanceOf[Product].productElement(index)
    }

    def encode(value: Any): Encoded = {
      encodeParameter(member.fold(value)((mirror, _) => Some(mirror.fromProduct(Tuple1(value)))))
    }

    def encodeMember(oneof: Oneof): Encoded = encodeParameter(Some(oneof))

    private def encodeParameter(field: Any): Encoded = {
      val bytes = message.toByteArray(replace(message.defaultValue, position, field))
      val input = CodedInputStream.newInstance(bytes)
      val tag = input.readTag()
      if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) { val _ = input.readRawVarint32() }
      Encoded(tag, bytes.drop(input.getTotalBytesRead), () => validatesUtf8(tag))
    }

    // The wire format does not tell us whether the codec enforces UTF-8.
    // Decode an invalid byte sequence to match the codec's behavior.
    private def validatesUtf8(tag: Int): Boolean = {
      val bytes = new ByteArrayOutputStream
      val output = CodedOutputStream.newInstance(bytes)
      output.writeUInt32NoTag(tag)
      output.writeByteArrayNoTag(Array(0xff.toByte))
      output.flush()
      try {
        val _ = message.parseFrom(bytes.toByteArray)
        false
      } catch {
        case _: InvalidProtocolBufferException => true
      }
    }

    private def replace(value: Any, position: List[(Mirror.Product, Int)], field: Any): Any = position match {
      case Nil => field
      case (mirror, index) :: rest =>
        val elements = value.asInstanceOf[Product].productIterator.toArray[Any]
        elements(index) = replace(elements(index), rest, field)
        mirror.fromProduct(Tuple.fromArray(elements))
    }
  }

  /**
   * The probe payload excludes the tag and any length prefix so the same checks
   * work for a scalar and a packed field containing one element.
   */
  final class Encoded(val tag: Int, payload: Array[Byte], val validatesUtf8: () => Boolean) {
    def payloadLength: Int = payload.length
    def isZigZag: Boolean = payload.length == 1 && payload(0) == 2
    def isVarintProbe: Boolean = payload.length == 1 && (payload(0) == 1 || payload(0) == 2)

    def tagOf(wireType: Int): Int = (WireFormat.getTagFieldNumber(tag) << 3) | wireType
  }

  // A packed tag gives only the length-delimited wire type. Keep the
  // element wire type so the same decoder can also read unpacked values.
  final case class Decoder(read: (ProtoReader, Any) => Any, elementWireType: Option[Int] = None)

  final class ValueType(
    val probe: Any,
    val decoder: Encoded => Decoder,
    val selection: Option[Selection[?, ?]] = None,
  )

  object ValueType {

    private def number(probe: Any, wireTypes: Set[Int])(read: (Encoded, Int) => CodedInputStream => Any) = new ValueType(
      probe = probe,
      decoder = encoded => {
        val wireType = probeWireType(encoded, wireTypes)
        val readValue = read(encoded, wireType)
        Decoder((reader, _) => readValue(reader.input), Some(wireType))
      },
    )

    /**
     * Numeric probes use one element with value 1 (or `true`). Its payload is
     * one byte for a varint and four or eight bytes for fixed-width types.
     * ZigZag encodes 1 as 2, so the byte also distinguishes signed ZigZag
     * fields from ordinary varints.
     */
    private def probeWireType(encoded: Encoded, wireTypes: Set[Int]): Int = {
      val wireType = encoded.payloadLength match {
        case 1 => WireFormat.WIRETYPE_VARINT
        case 4 => WireFormat.WIRETYPE_FIXED32
        case 8 => WireFormat.WIRETYPE_FIXED64
        case length => throw IllegalStateException(s"a selection probe was encoded in $length bytes, expected 1, 4, or 8")
      }
      if (!wireTypes.contains(wireType)) {
        throw IllegalStateException(s"a selection probe was encoded with wire type $wireType, expected one of $wireTypes")
      }
      if (wireType == WireFormat.WIRETYPE_VARINT && !encoded.isVarintProbe) {
        throw IllegalStateException("a varint selection probe must encode to 1, or to 2 when zigzag encoded")
      }
      wireType
    }

    private def delimited(probe: Any)(read: (ProtoReader, Any) => Any) =
      new ValueType(probe = probe, decoder = _ => Decoder(read))

    val int: ValueType = number(1, Set(WireFormat.WIRETYPE_VARINT, WireFormat.WIRETYPE_FIXED32)) { (encoded, wireType) =>
      if (wireType == WireFormat.WIRETYPE_VARINT) {
        if (encoded.isZigZag) input => input.readSInt32() else input => input.readInt32()
      } else input => input.readFixed32()
    }
    val long: ValueType = number(1L, Set(WireFormat.WIRETYPE_VARINT, WireFormat.WIRETYPE_FIXED64)) { (encoded, wireType) =>
      if (wireType == WireFormat.WIRETYPE_VARINT) {
        if (encoded.isZigZag) input => input.readSInt64() else input => input.readInt64()
      } else input => input.readFixed64()
    }
    val float: ValueType = number(1f, Set(WireFormat.WIRETYPE_FIXED32)) { (_, _) => input => input.readFloat() }
    val double: ValueType = number(1d, Set(WireFormat.WIRETYPE_FIXED64)) { (_, _) => input => input.readDouble() }
    val boolean: ValueType = number(true, Set(WireFormat.WIRETYPE_VARINT)) { (_, _) => input => input.readBool() }
    val string: ValueType = new ValueType(
      probe = "a",
      decoder = encoded =>
        if (encoded.validatesUtf8()) Decoder((reader, _) => reader.input.readStringRequireUtf8())
        else Decoder((reader, _) => reader.input.readString()),
    )
    val bytes: ValueType = delimited(ByteString.copyFromUtf8("a"))((reader, _) => reader.input.readBytes())

    def openEnum(fromValue: Int => Any): ValueType =
      number(fromValue(1), Set(WireFormat.WIRETYPE_VARINT)) { (_, _) => input => fromValue(input.readEnum()) }

    def message[M](codec: MessageCodec[M]): ValueType = delimited(codec.defaultValue) { (reader, previous) =>
      if (previous == null) codec.readDelimited(reader) else codec.readDelimited(reader, previous.asInstanceOf[M])
    }

    def selected[M](codec: MessageCodec[M], selection: Selection[M, ?]): ValueType = new ValueType(
      probe = codec.defaultValue,
      decoder = _ => Decoder((reader, previous) => reader.message(selection.readSlots(reader, previous.asInstanceOf[Array[Any] | Null]))),
      selection = Some(selection),
    )
  }

  enum Kind(val valueType: ValueType) {
    case Plain(tpe: ValueType) extends Kind(tpe)
    case Optional(tpe: ValueType) extends Kind(tpe)
    case Repeated(tpe: ValueType) extends Kind(tpe)

    case Member(tpe: ValueType, mirror: Mirror.Product) extends Kind(tpe)

    def probe: Any = this match {
      case Plain(tpe) => tpe.probe
      case Member(tpe, _) => tpe.probe
      case Optional(tpe) => Some(tpe.probe)
      case Repeated(tpe) => Chunk.single(tpe.probe)
    }

    def initial(step: Step): Any = this match {
      case Plain(_) => step.default
      case Optional(_) | Member(_, _) => None
      // Allocate the builder only when the first element arrives.
      case Repeated(_) => null
    }

    def finish: Option[Any => Any] = this match {
      case Repeated(_) => Some {
          _.asInstanceOf[Matchable] match {
            case builder: ChunkBuilder[?] => builder.result()
            case _ => Chunk.empty
          }
        }
      case _ => valueType.selection.map { selection =>
          _.asInstanceOf[Option[Array[Any]]].map(selection.finish(_))
        }
    }
  }

  private object Absent

  def apply(fields: List[Field], oneofs: List[List[OneofMember]]): SelectionReader = {
    val defaults = fields.map(_.default).toArray
    val indexed = fields.zipWithIndex
    new SelectionReader(
      root = node(indexed.map((field, slot) => Remaining(field.steps, field.kind, slot)), oneofs, defaults),
      defaults = defaults,
      finishers = indexed.flatMap((field, slot) => field.finisher(slot)).toArray,
    )
  }

  private case class Remaining(steps: List[Step], kind: Kind, slot: Int)

  private def node(fields: List[Remaining], oneofs: List[List[OneofMember]], defaults: Array[Any]): Node = {
    val steps = fields.groupBy(_.steps.head.name).values.toList
    val targets = steps.flatMap {
      case Remaining(step :: Nil, kind, slot) :: Nil => leaf(step.encode(kind.probe), kind, slot)
      case nested =>
        val step = nested.head.steps.head
        val next = nested.map(field => field.copy(steps = field.steps.tail))
        val empty = next.head.steps.head.message.defaultValue
        val encoded = step.encode(if (step.member.isEmpty) Some(empty) else empty)
        List(encoded.tag -> Target.Message(node(next, oneofs, defaults)))
    }.toMap
    val members = fields
      .flatMap(field => field.steps.head.member.map((_, oneof) => oneof -> field))
      .groupMap(_._1)(_._2)
      .toList
      .flatMap { (oneof, selected) =>
        oneofs(oneof).map(member => (member, selected.head.steps.head.encodeMember(member.value).tag, selected))
      }
    val replaced = replacedSlots(members)
    // Register every oneof tag so even a skipped member clears earlier values.
    // Selected members override these entries with their decoders.
    val skipped = members.map((member, tag, _) => tag -> member.isKnown.fold(Target.Skip)(Target.ClosedEnum(_))).toMap
    val allTargets = skipped ++ targets
    val tags = allTargets.keys.toArray.sorted
    new Node(
      initial = fields.collect {
        case Remaining(step :: Nil, kind, slot) if defaults(slot) == Absent => slot -> kind.initial(step)
      }.toArray,
      tags = tags,
      targets = tags.map(allTargets),
      replaced = tags.map(replaced.getOrElse(_, Array.emptyIntArray)),
      defaults = defaults,
    )
  }

  /**
   * A different oneof member clears every slot under the previous member. Keep
   * slots for the same member so successive occurrences of a message can merge.
   */
  private def replacedSlots(members: List[(OneofMember, Int, List[Remaining])]): Map[Int, Array[Int]] = {
    members.map { (member, tag, selected) =>
      tag -> selected.filter(_.steps.head.name != member.name).map(_.slot).toArray
    }.toMap
  }

  private def leaf(encoded: Encoded, kind: Kind, slot: Int): List[(Int, Target)] = {
    val Decoder(read, elementWireType) = kind.valueType.decoder(encoded)
    kind match {
      case Kind.Plain(_) => List(encoded.tag -> Target.Value(slot, read))
      case Kind.Optional(_) =>
        val readOption = (reader: ProtoReader, previous: Any) =>
          previous.asInstanceOf[Matchable] match {
            case Some(value) => Some(read(reader, value))
            case _ => Some(read(reader, null))
          }
        List(encoded.tag -> Target.Value(slot, readOption))
      case Kind.Member(_, mirror) =>
        val readMember = (reader: ProtoReader, previous: Any) => {
          val value = previous.asInstanceOf[Matchable] match {
            case Some(member) => member.asInstanceOf[Product].productElement(0)
            case _ => null
          }
          Some(mirror.fromProduct(Tuple1(read(reader, value))))
        }
        List(encoded.tag -> Target.Value(slot, readMember))
      case Kind.Repeated(tpe) =>
        elementWireType match {
          case None =>
            // Each repeated element is independent, so its slots can be released immediately.
            val readElement = tpe.selection.fold(read) { selection => (reader, _) =>
              selection.finish(read(reader, null).asInstanceOf[Array[Any]])
            }
            List(encoded.tag -> Target.Element(slot, readElement))
          case Some(wireType) =>
            // Protobuf accepts both packed and unpacked encodings of the same field.
            List(
              encoded.tagOf(wireType) -> Target.Element(slot, read),
              encoded.tagOf(WireFormat.WIRETYPE_LENGTH_DELIMITED) -> Target.Packed(slot, read),
            )
        }
    }
  }

  private enum Target {
    case Message(node: Node)
    case Value(slot: Int, read: (ProtoReader, Any) => Any)
    case Element(slot: Int, read: (ProtoReader, Any) => Any)
    case Packed(slot: Int, read: (ProtoReader, Any) => Any)

    case Skip

    case ClosedEnum(isKnown: Int => Boolean)
  }

  /**
   * Each node handles one message. A single lookup in the sorted `tags` array
   * locates both the decoder in `targets` and the slots to clear in `replaced`.
   */
  private final class Node(
    initial: Array[(Int, Any)],
    tags: Array[Int],
    targets: Array[Target],
    replaced: Array[Array[Int]],
    defaults: Array[Any],
  ) {

    def read(reader: ProtoReader, slots: Array[Any]): Unit = {
      // Even a zero-length message is present. Later occurrences merge into
      // these slots, so only initialize them on the first occurrence.
      var i = 0
      while (i < initial.length) {
        val (slot, value) = initial(i)
        if (slots(slot).asInstanceOf[AnyRef] eq Absent) slots(slot) = value
        i += 1
      }
      var previous = 0
      reader.fields { tag =>
        val index = find(tag, previous)
        if (index < 0) false
        else {
          previous = index
          val target = targets(index)
          if (!target.isInstanceOf[Target.ClosedEnum]) reset(slots, replaced(index))
          target match {
            case Target.Message(node) =>
              reader.message(node.read(reader, slots))
              true
            case Target.Value(slot, read) =>
              slots(slot) = read(reader, slots(slot))
              true
            case Target.Element(slot, read) =>
              builder(slots, slot) += read(reader, null)
              true
            case Target.Packed(slot, read) =>
              val values = builder(slots, slot)
              reader.packed { val _ = values += read(reader, null) }
              true
            case Target.Skip => false
            case Target.ClosedEnum(isKnown) =>
              if (isKnown(reader.input.readEnum())) reset(slots, replaced(index))
              true
          }
        }
      }
    }

    private def reset(slots: Array[Any], replaced: Array[Int]): Unit = {
      var i = 0
      while (i < replaced.length) {
        slots(replaced(i)) = defaults(replaced(i))
        i += 1
      }
    }

    // Repeated tags and ascending field order are common. Check the current
    // and next entries before falling back to binary search.
    private def find(tag: Int, previous: Int): Int = {
      if (previous < tags.length && tags(previous) == tag) previous
      else if (previous + 1 < tags.length && tags(previous + 1) == tag) previous + 1
      else util.Arrays.binarySearch(tags, tag)
    }

    private def builder(slots: Array[Any], slot: Int): ChunkBuilder[Any] = slots(slot).asInstanceOf[Matchable] match {
      case builder: ChunkBuilder[Any @unchecked] => builder
      case _ =>
        val builder = ChunkBuilder.make[Any]()
        slots(slot) = builder
        builder
    }
  }
}
