package zga.common

import java.util.Locale

private[zga] object ProtoNameDerivation {

  /**
   * Lowercases the first character, then replaces each subsequent uppercase
   * letter with an underscore and its lowercase form.
   *
   * Both `fieldName` and `FieldName` become `field_name`. Digits stay
   * unchanged, so `version4Name` becomes `version4_name`.
   */
  def derive(scalaName: String): String = {
    val name = scalaName.take(1).toLowerCase(Locale.ROOT) + scalaName.drop(1)
    name.flatMap(c => if (c.isUpper) s"_${c.toLower}" else c.toString)
  }
}
