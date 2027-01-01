package zga.common

import com.google.protobuf.CodedInputStream
import io.grpc.MethodDescriptor
import zio.Chunk

import java.io.InputStream
import scala.annotation.compileTimeOnly
import scala.annotation.targetName
import scala.language.dynamics

/**
 * Decodes selected fields of a protobuf message `M` directly into an `A`. The
 * reader skips unselected fields and never constructs the root message.
 *
 * {{{
 * import zga.common.Selection
 * import zga.common.Selection.*
 *
 * val selection = Selection[Node] { node =>
 *   (node.name, node.child.?.number)
 * }
 * selection.fieldPaths // List("name", "child.number")
 * }}}
 *
 * The macro replaces field accesses with decoded values. Use the lambda
 * parameter only to select fields. The rest of the lambda runs once per decoded
 * message.
 *
 * Selecting a message directly decodes it in full. Use `.?` to select
 * individual fields or `.as` to reuse another selection. Selecting a whole
 * oneof returns its active member. Use `.when` to select a specific member.
 *
 * The macro builds each nested selection once, so an argument to `.as` cannot
 * depend on values defined inside the lambda. A field read with `.as` can only
 * be selected once. Bind the result to a `val` to reuse it.
 *
 * Create the selection once and reuse it. Construction runs the generated codec
 * to determine how each selected field is encoded.
 *
 * Maps, proto2 closed enums and fields mapped to `java.time` enums are
 * unsupported.
 *
 * @param fieldPaths
 *   Selected paths in protobuf names. A whole oneof contributes a path for each
 *   member. Paths include fields selected by `.as` but stop at repeated fields.
 */
final class Selection[M, A] private (
  val fieldPaths: List[String],
  reader: SelectionReader,
  build: Array[Any] => A,
) {

  def parseFrom(bytes: Array[Byte]): A = parse(CodedInputStream.newInstance(bytes))

  private[zga] def readSlots(input: ProtoReader, previous: Array[Any] | Null): Array[Any] = reader.read(input, previous)

  private[zga] def finish(slots: Array[Any]): A = build(reader.finish(slots))

  private def parse(input: CodedInputStream): A = {
    val slots = readSlots(ProtoReader(input), previous = null)
    input.checkLastTagWas(0)
    finish(slots)
  }

  private[zga] def marshaller: MethodDescriptor.Marshaller[A] = new MethodDescriptor.Marshaller[A] {
    override def stream(value: A) = throw UnsupportedOperationException("a selection of a message's fields cannot be written")
    override def parse(stream: InputStream) = {
      MessageCodec.parseStream(stream, parseFrom(Array.emptyByteArray))(Selection.this.parse)
    }
  }
}

object Selection {

  def apply[M]: Builder[M] = new Builder[M]

  private[zga] def create[M, A](
    fields: List[SelectionReader.Field],
    oneofs: List[List[SelectionReader.OneofMember]],
    build: Array[Any] => A,
  ): Selection[M, A] = new Selection(fields.flatMap(_.paths), SelectionReader(fields, oneofs), build)

  final class Builder[M] private[Selection] {
    inline def apply[A](inline select: M => A): Selection[M, A] = ${ SelectionMacro.selection[M, A]('select) }
  }

  /**
   * Gives fields accessed through `.?` their optional types while the compiler
   * checks the lambda, before the selection macro replaces the accesses.
   */
  sealed trait Navigation[T] extends Dynamic {
    transparent inline def selectDynamic(inline name: String): Any = ${ SelectionMacro.navigate[T]('this, 'name) }
  }

  @compileTimeOnly("select a field inside a Selection")
  def selectedField[A](parent: Navigation[?], name: String): A = throw UnsupportedOperationException()

  extension [T](field: Option[T]) {

    /**
     * Selects a nested field. A missing parent or inactive oneof member gives
     * `None`. A present parent preserves the field's value, including defaults
     * and empty collections. Optional fields keep a single layer of `Option`.
     */
    @compileTimeOnly("`.?` can only be used on a field inside a Selection")
    def ? : Navigation[T] = throw UnsupportedOperationException()
  }

  extension [O <: Oneof](oneof: Option[O]) {

    /**
     * Returns `Some` only when `C` is the active member of the oneof.
     */
    @compileTimeOnly("`.when` can only be used on a oneof inside a Selection")
    def when[C <: O]: Option[C] = throw UnsupportedOperationException()
  }

  extension [M](message: Option[M]) {

    /**
     * Decodes the selected fields of a present message and returns `None` when
     * the message is absent.
     */
    @compileTimeOnly("`.as` can only be used on a field inside a Selection")
    def as[A](selection: Selection[M, A]): Option[A] = throw UnsupportedOperationException()
  }

  extension [M](messages: Option[Chunk[M]]) {

    /**
     * Decodes each element under an optional parent. A missing parent gives
     * `None`, while a present parent with no elements gives
     * `Some(Chunk.empty)`.
     */
    @targetName("asRepeated")
    @compileTimeOnly("`.as` can only be used on a field inside a Selection")
    def as[A](selection: Selection[M, A]): Option[Chunk[A]] = throw UnsupportedOperationException()
  }

  extension [M](messages: Chunk[M]) {

    /**
     * Applies the same selection to each element without decoding the full
     * messages.
     */
    @compileTimeOnly("`.as` can only be used on a field inside a Selection")
    def as[A](selection: Selection[M, A]): Chunk[A] = throw UnsupportedOperationException()
  }
}
