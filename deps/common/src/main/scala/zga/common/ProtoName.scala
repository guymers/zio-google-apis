package zga.common

import scala.annotation.StaticAnnotation

/**
 * Preserves a field's original proto name when the [[Selection]] macro cannot
 * derive it from the generated Scala name.
 *
 * The compiler stores this annotation only in TASTy, where the macro reads it
 * at compile time.
 */
final class ProtoName(name: String) extends StaticAnnotation
