package zga.common

import com.google.protobuf.ByteString
import zga.common.SelectionReader.Field
import zga.common.SelectionReader.Kind
import zga.common.SelectionReader.OneofMember
import zga.common.SelectionReader.Step
import zga.common.SelectionReader.ValueType
import zio.Chunk

import scala.annotation.tailrec
import scala.collection.mutable
import scala.deriving.Mirror
import scala.quoted.*

/**
 * Rewrites the selection lambda to read from [[SelectionReader]] slots. Each
 * distinct field path gets one slot, so repeated accesses share the same
 * decoded value.
 */
private[zga] object SelectionMacro {

  // Large messages export fields from nested case classes. The reader needs
  // the constructor parameter at each level to set a field when probing its encoding.
  private def locate(using q: Quotes)(message: q.reflect.TypeRepr, name: String): Option[(q.reflect.Symbol, List[(q.reflect.TypeRepr, Int)])] = {
    import q.reflect.*
    def isPart(field: TypeRepr): Boolean = {
      val symbol = field.typeSymbol
      symbol.flags.is(Flags.Case) && symbol.owner == message.typeSymbol.companionModule.moduleClass
    }

    def loop(tpe: TypeRepr): Option[(Symbol, List[(TypeRepr, Int)])] = {
      val fields = tpe.typeSymbol.caseFields.zipWithIndex
      fields.collectFirst {
        case (field, index) if field.name == name && !isPart(tpe.memberType(field)) => (field, List((tpe, index)))
      }.orElse {
        fields.iterator.filter((field, _) => isPart(tpe.memberType(field))).flatMap { (part, index) =>
          loop(tpe.memberType(part)).map((field, position) => (field, (tpe, index) :: position))
        }.nextOption()
      }
    }

    loop(message)
  }

  // Keep the message inside a oneof navigable through .value. Other fields
  // need at most one Option, even when several ancestors can be absent.
  def navigate[T: Type](parent: Expr[Selection.Navigation[T]], name: Expr[String])(using Quotes): Expr[Any] = {
    import quotes.reflect.*
    val message = TypeRepr.of[T].dealias
    val field = name.valueOrAbort
    if (!message.typeSymbol.flags.is(Flags.Case)) report.errorAndAbort("`.?` can only go into a message or a member of a oneof")
    val (symbol, position) = locate(message, field).getOrElse(report.errorAndAbort(s"${message.show} has no field named '$field'"))
    val value = position.last._1.memberType(symbol).widen.dealias
    value.asType match {
      case '[t] if message <:< TypeRepr.of[Oneof] && value.typeSymbol.flags.is(Flags.Case) =>
        '{ Selection.selectedField[Selection.Navigation[t]]($parent, $name) }
      case '[Option[t]] => '{ Selection.selectedField[Option[t]]($parent, $name) }
      case '[t] => '{ Selection.selectedField[Option[t]]($parent, $name) }
    }
  }

  def selection[M: Type, A: Type](select: Expr[M => A])(using Quotes): Expr[Selection[M, A]] = {
    import quotes.reflect.*

    case class Selected(names: List[String], steps: List[Expr[Step]], kind: Expr[Kind], nested: Boolean)

    // A oneof adds Scala accessors that have no protobuf field of their own.
    // Track .when (Member) and .? (Opened) so .value adds no step to the path.
    enum Path {
      case Message(tpe: TypeRepr, names: List[String], steps: List[Expr[Step]])
      case Value(tpe: TypeRepr, names: List[String], steps: List[Expr[Step]])
      case Members(tpe: TypeRepr, parent: Path.Message, position: Expr[List[(Mirror.Product, Int)]])
      case Member(tpe: TypeRepr, names: List[String], steps: List[Expr[Step]])
      case Opened(tpe: TypeRepr, names: List[String], steps: List[Expr[Step]])
      case Nested(selected: Selected)
    }

    val markers = TypeRepr.of[Selection.type].typeSymbol
    def marker(name: String) = markers.methodMember(name).toSet
    val goInto = marker("?")
    val navigated = marker("selectedField")
    val whenMember = marker("when")
    val asSelection = marker("as")

    def summon[T: Type](pos: Position): Expr[T] = Expr.summon[T].getOrElse {
      report.errorAndAbort(s"cannot find a ${Type.show[T]}", pos)
    }

    def mirror(tpe: TypeRepr, pos: Position): Expr[Mirror.Product] = tpe.asType match {
      case '[t] => '{ ${ summon[Mirror.ProductOf[t]](pos) }: Mirror.Product }
    }

    def codec(tpe: TypeRepr, pos: Position): Expr[MessageCodec[?]] = tpe.asType match {
      case '[t] => summon[MessageCodec[t]](pos)
    }

    def protoName(annotated: Symbol, name: String): String = {
      annotated.annotations.collectFirst {
        case Apply(Select(New(tpt), _), List(Literal(StringConstant(value)))) if tpt.tpe =:= TypeRepr.of[ProtoName] => value
      }.getOrElse(ProtoNameDerivation.derive(name))
    }

    def valueType(tpe: TypeRepr, pos: Position): Expr[ValueType] = tpe.dealias.asType match {
      case '[Int] => '{ ValueType.int }
      case '[Long] => '{ ValueType.long }
      case '[Float] => '{ ValueType.float }
      case '[Double] => '{ ValueType.double }
      case '[Boolean] => '{ ValueType.boolean }
      case '[String] => '{ ValueType.string }
      case '[ByteString] => '{ ValueType.bytes }
      case '[t] =>
        val companion = tpe.typeSymbol.companionModule
        val fromValue = if (companion.exists) companion.methodMember("fromValue") else Nil
        Expr.summon[MessageCodec[t]] match {
          case Some(codec) => '{ ValueType.message($codec) }
          case None => fromValue match {
              case method :: Nil if tpe.typeSymbol.flags.is(Flags.Trait) =>
                val function = Ref(companion).select(method).etaExpand(Symbol.spliceOwner).asExprOf[Int => t]
                '{ ValueType.openEnum($function) }
              case _ => report.errorAndAbort(s"selecting a field of type ${tpe.show} is not supported", pos)
            }
        }
    }

    def kind(tpe: TypeRepr, pos: Position): Expr[Kind] = tpe.dealias.asType match {
      case '[Option[t]] => '{ Kind.Optional(${ valueType(TypeRepr.of[t], pos) }) }
      case '[Chunk[t]] => '{ Kind.Repeated(${ valueType(TypeRepr.of[t], pos) }) }
      case _ => '{ Kind.Plain(${ valueType(tpe, pos) }) }
    }

    def step(message: TypeRepr, name: String, position: Expr[List[(Mirror.Product, Int)]], member: Expr[Option[(Mirror.Product, Int)]], pos: Position) =
      '{ new Step(name = ${ Expr(name) }, codec = ${ codec(message, pos) }, position = $position, member = $member) }

    // Setting a oneof member forces the codec to write its tag even when the
    // member holds its default value.
    def memberValue(tpe: TypeRepr, pos: Position): Term = tpe.dealias.asType match {
      case '[Int] => '{ 0 }.asTerm
      case '[Long] => '{ 0L }.asTerm
      case '[Float] => '{ 0f }.asTerm
      case '[Double] => '{ 0d }.asTerm
      case '[Boolean] => '{ false }.asTerm
      case '[String] => '{ "" }.asTerm
      case '[ByteString] => '{ ByteString.EMPTY }.asTerm
      case '[Option[?]] => '{ None }.asTerm
      case '[t] =>
        Expr.summon[MessageCodec[t]] match {
          case Some(codec) => '{ $codec.defaultValue }.asTerm
          case None =>
            val companion = tpe.typeSymbol.companionModule
            val method = if (tpe.typeSymbol.flags.is(Flags.Trait)) "fromValue" else "fromOrdinal"
            companion.methodMember(method) match {
              case function :: Nil => Ref(companion).select(function).appliedTo(Literal(IntConstant(0)))
              case _ => report.errorAndAbort(s"a oneof with a member of type ${tpe.show} is not supported", pos)
            }
        }
    }

    def isKnown(tpe: TypeRepr): Expr[Option[Int => Boolean]] = {
      val companion = tpe.typeSymbol.companionModule
      val fromValue = if (tpe.typeSymbol.flags.is(Flags.Enum) && companion.exists) companion.methodMember("fromValue") else Nil
      fromValue match {
        case method :: Nil =>
          '{ Some((number: Int) => ${ Ref(companion).select(method).appliedTo('number.asTerm).asExprOf[Option[Any]] }.isDefined) }
        case _ => '{ None }
      }
    }

    // An unselected member can supersede a selected one, so the reader needs
    // the tags of every member of the oneof.
    val oneofs = mutable.ListBuffer.empty[(TypeRepr, Expr[List[OneofMember]])]

    def oneofIndex(oneof: TypeRepr, pos: Position): Int = oneofs.indexWhere(_._1 =:= oneof) match {
      case -1 =>
        val members = oneof.typeSymbol.children.map { symbol =>
          val tpe = symbol.typeRef
          val valueTpe = tpe.memberType(symbol.caseFields.head).widen
          val value = Select.unique(New(Inferred(tpe)), "<init>").appliedTo(memberValue(valueTpe, pos)).asExprOf[Oneof]
          '{ new OneofMember(name = ${ Expr(protoName(symbol, symbol.name)) }, value = $value, isKnown = ${ isKnown(valueTpe) }) }
        }
        oneofs += oneof -> Expr.ofList(members)
        oneofs.length - 1
      case index => index
    }

    def field(parent: Path.Message, name: String, pos: Position): Option[Path] = {
      locate(parent.tpe, name).map { (symbol, parameters) =>
        val position = Expr.ofList(parameters.map((tpe, index) => '{ (${ mirror(tpe, pos) }, ${ Expr(index) }) }))
        val tpe = parameters.last._1.memberType(symbol).widen
        tpe.asType match {
          case '[Option[t]] if TypeRepr.of[t] <:< TypeRepr.of[Oneof] => Path.Members(TypeRepr.of[t].dealias, parent, position)
          case _ =>
            val parameter = parameters.last._1.typeSymbol.primaryConstructor.paramSymss.flatten.find(_.name == name)
            val fieldName = protoName(parameter.getOrElse(symbol), name)
            Path.Value(tpe, parent.names :+ fieldName, parent.steps :+ step(parent.tpe, fieldName, position, '{ None }, pos))
        }
      }
    }

    def definitions(term: Term): Set[Symbol] = {
      val collect = new TreeAccumulator[Set[Symbol]] {
        override def foldTree(symbols: Set[Symbol], tree: Tree)(owner: Symbol): Set[Symbol] = tree match {
          // Pattern variables appear as Bind nodes and can also be captured by .as.
          case _: Definition | _: Bind => foldOverTree(symbols + tree.symbol, tree)(owner)
          case _ => foldOverTree(symbols, tree)(owner)
        }
      }
      collect.foldTree(Set.empty, term)(Symbol.spliceOwner)
    }

    @tailrec
    def lambda(term: Term): (Symbol, Term) = term match {
      case Inlined(_, Nil, expr) => lambda(expr)
      case Typed(expr, _) => lambda(expr)
      case Block(Nil, expr) => lambda(expr)
      case Lambda(List(parameter), body) => (parameter.symbol, body)
      case _ => report.errorAndAbort("the fields have to be selected in a function literal", term.pos)
    }

    val (message, body) = lambda(select.asTerm)
    val definedInBody = mutable.Set.empty[Symbol]

    // The nested selection is built once, outside the per-message lambda.
    // Reject references that would be out of scope after moving it.
    def checkOutsideOfFunction(selection: Term): Unit = {
      val inside = definedInBody.toSet -- definitions(selection)
      val check = new TreeTraverser {
        override def traverseTree(tree: Tree)(owner: Symbol): Unit = {
          val symbol = tree match {
            case _: Ident | _: TypeIdent => tree.symbol
            case _ => Symbol.noSymbol
          }
          if (symbol == message) {
            report.errorAndAbort(s"a selection given to `.as` is created once, so it cannot use the message '${symbol.name}'", tree.pos)
          }
          if (inside.contains(symbol)) {
            report.errorAndAbort(
              s"a selection given to `.as` is created once, so define '${symbol.name}' outside of the function that selects the fields",
              tree.pos,
            )
          }
          traverseTreeChildren(tree)(owner)
        }
      }
      check.traverseTree(selection)(Symbol.spliceOwner)
    }

    // Scala binds the receiver of an inline selectDynamic to a temporary,
    // sometimes hoisted into a block for chained access such as .value.text.
    val receivers = mutable.Map.empty[Symbol, Term]
    def receiver(statement: Statement): Boolean = statement match {
      case binding: ValDef if binding.symbol.termRef.widen.typeSymbol == TypeRepr.of[Selection.Navigation[?]].typeSymbol =>
        binding.rhs.foreach(rhs => receivers(binding.symbol) = rhs)
        true
      case _ => false
    }

    def memberPath(oneof: TypeRepr, parent: Path.Message, position: Expr[List[(Mirror.Product, Int)]], member: TypeRepr, pos: Position): Path.Member = {
      val symbol = member.typeSymbol
      if (!symbol.flags.is(Flags.Case)) report.errorAndAbort(s"${member.show} is not a member of the oneof", pos)
      val name = protoName(symbol, symbol.name)
      val memberMirror = '{ Some((${ mirror(member, pos) }, ${ Expr(oneofIndex(oneof, pos)) })) }
      Path.Member(member, parent.names :+ name, parent.steps :+ step(parent.tpe, name, position, memberMirror, pos))
    }

    // Inline expansions can wrap a receiver's type ascription in several
    // layers. Preserve ascriptions on selected values at their use sites so
    // widening one use cannot change the type of a shared slot.
    def path(term: Term, asReceiver: Boolean): Option[Path] = term match {
      case Inlined(_, bindings, expr) if bindings.forall(receiver) => path(expr, asReceiver)
      case Block(bindings, expr) if bindings.forall(receiver) => path(expr, asReceiver)
      case Typed(expr, _) if asReceiver => path(expr, asReceiver = true)
      case ident: Ident if receivers.contains(ident.symbol) => path(receivers(ident.symbol), asReceiver = true)
      case ident: Ident if ident.symbol == message => Some(Path.Message(TypeRepr.of[M].dealias, Nil, Nil))

      case Apply(TypeApply(function, _), List(on)) if goInto.contains(function.symbol) =>
        path(on, asReceiver = true).map {
          case Path.Value(tpe, names, steps) => tpe.asType match {
              case '[Option[t]] if TypeRepr.of[t].typeSymbol.flags.is(Flags.Case) =>
                Path.Message(TypeRepr.of[t].dealias, names, steps)
              case _ => report.errorAndAbort(s"`.?` can only go into a message or a member of a oneof, not a ${tpe.show}", on.pos)
            }
          case Path.Member(tpe, names, steps) => Path.Opened(tpe, names, steps)
          case _ => report.errorAndAbort("`.?` can only go into a message or a member of a oneof", on.pos)
        }

      case TypeApply(Apply(TypeApply(function, _), List(on)), List(member)) if whenMember.contains(function.symbol) =>
        path(on, asReceiver = true).map {
          case Path.Members(tpe, parent, position) =>
            memberPath(tpe, parent, position, member.tpe.dealias, term.pos)
          case _ => report.errorAndAbort("`.when` can only be used on a oneof of the message", on.pos)
        }

      case Apply(TypeApply(Apply(TypeApply(function, List(nested)), List(on)), _), List(selection)) if asSelection.contains(function.symbol) =>
        path(on, asReceiver = true).map {
          case Path.Value(tpe, names, steps) =>
            checkOutsideOfFunction(selection)
            val selected = nested.tpe.asType match {
              case '[m] => '{ ValueType.selected(${ summon[MessageCodec[m]](term.pos) }, ${ selection.asExprOf[Selection[m, ?]] }) }
            }
            val kind = if (tpe <:< TypeRepr.of[Chunk[Any]]) '{ Kind.Repeated($selected) } else '{ Kind.Optional($selected) }
            Path.Nested(Selected(names, steps, kind, nested = true))
          case _ => report.errorAndAbort("`.as` can only be used on a message field", on.pos)
        }

      case Apply(TypeApply(function, _), List(on, name)) if navigated.contains(function.symbol) =>
        access(on, name.asExprOf[String].valueOrAbort, term)
      case Select(on, name) => access(on, name, term)
      case _ => None
    }

    def access(on: Term, name: String, term: Term): Option[Path] = path(on, asReceiver = true).flatMap {
      case parent: Path.Message => field(parent, name, term.pos)
      case Path.Opened(tpe, names, steps) if name == "value" =>
        val value = tpe.memberType(tpe.typeSymbol.caseFields.head).widen.dealias
        if (value.typeSymbol.flags.is(Flags.Case)) Some(Path.Message(value, names, steps))
        else {
          report.errorAndAbort("select the member itself, as its value has no default when it is not set: `.when[...].map(_.value)`", term.pos)
        }
      case _ => None
    }

    def selected(path: Path, pos: Position): Selected = path match {
      case Path.Value(tpe, names, steps) => Selected(names, steps, kind(tpe, pos), nested = false)
      case Path.Member(tpe, names, steps) =>
        val value = tpe.memberType(tpe.typeSymbol.caseFields.head).widen
        Selected(names, steps, '{ Kind.Member(${ valueType(value, pos) }, ${ mirror(tpe, pos) }) }, nested = false)
      case Path.Nested(selected) => selected
      case Path.Members(_, _, _) => report.errorAndAbort("expected a single field", pos)
      case Path.Message(_, _, _) | Path.Opened(_, _, _) =>
        report.errorAndAbort("the message can only be used to select fields, use `.?` only to go into a field", pos)
    }

    val fields = mutable.ListBuffer.empty[(Selected, ValDef)]

    def replaceFields(slots: Expr[Array[Any]], owner: Symbol): Term = {
      def fieldRef(found: Path, tpe: TypeRepr, pos: Position): Term = {
        val field = selected(found, pos)
        val names = field.names
        fields.find { (other, _) => other.names.startsWith(names) || names.startsWith(other.names) } match {
          case Some((other, _)) if other.names != names =>
            report.errorAndAbort(s"'${names.mkString(".")}' and '${other.names.mkString(".")}' overlap", pos)
          // Two .as calls on the same path could decode different values.
          case Some((other, _)) if field.nested || other.nested =>
            report.errorAndAbort(s"'${names.mkString(".")}' is read with `.as` so can only be selected once, assign it to a `val` to use it again", pos)
          case Some((_, binding)) => Ref(binding.symbol)
          case None =>
            // A field used in a pattern must remain a stable identifier.
            val slot = fields.size
            val symbol = Symbol.newVal(owner, s"Field$slot", tpe, Flags.EmptyFlags, Symbol.noSymbol)
            val value = tpe.asType match {
              case '[t] => '{ $slots(${ Expr(slot) }).asInstanceOf[t] }.asTerm
            }
            fields += field -> ValDef(symbol, Some(value.changeOwner(symbol)))
            Ref(symbol)
        }
      }

      val replace = new TreeMap {
        override def transformTerm(tree: Term)(owner: Symbol): Term = path(tree, asReceiver = false) match {
          // The reader resets the other members on every oneof change. At
          // most one slot is populated, even across merged messages.
          case Some(Path.Members(oneof, parent, position)) =>
            oneof.asType match {
              case '[o] =>
                val members = oneof.typeSymbol.children.map { child =>
                  val member = memberPath(oneof, parent, position, child.typeRef, tree.pos)
                  child.typeRef.asType match {
                    case '[c] => fieldRef(member, TypeRepr.of[Option[c]], tree.pos).asExprOf[Option[o]]
                  }
                }
                members.reduceRight((left, right) => '{ $left.orElse($right) }).asTerm
            }
          case Some(found) => fieldRef(found, tree.tpe.widen, tree.pos)
          case None => super.transformTerm(tree)(owner)
        }
      }
      // Changing owners creates new symbols. Collect them afterwards so the
      // capture check for .as sees the same symbols as the rewritten lambda.
      val moved = body.changeOwner(owner)
      definedInBody ++= definitions(moved)
      val replaced = replace.transformTerm(moved)(owner)
      Block(fields.toList.map(_._2), replaced)
    }

    val build = '{ (slots: Array[Any]) => ${ replaceFields('slots, Symbol.spliceOwner).asExprOf[A] } }
    if (fields.isEmpty) {
      report.errorAndAbort("no fields are selected", select.asTerm.pos)
    }
    val readers = Expr.ofList(fields.toList.map((field, _) => '{ new Field(steps = ${ Expr.ofList(field.steps) }, kind = ${ field.kind }) }))
    '{ Selection.create[M, A](fields = $readers, oneofs = ${ Expr.ofList(oneofs.toList.map(_._2)) }, build = $build) }
  }
}
