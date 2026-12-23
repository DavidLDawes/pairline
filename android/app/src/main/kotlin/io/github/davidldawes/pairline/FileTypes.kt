// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

/** The type of a file nothing is known about. */
internal const val GENERIC_TYPE = "application/octet-stream"

/** The MIME type that a file [name]'s extension stands for in [lookup], which knows them in lower case. */
internal fun typeByName(name: String, lookup: (String) -> String?): String =
    name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }?.let(lookup) ?: GENERIC_TYPE
