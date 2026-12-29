package missing

import sqala.*

data class A(val x: Int)

val query = from<A>() // error@13: This SQL operation requires the sqala compiler plugin
val ids = query.map { it.x } // error@17: This SQL operation requires the sqala compiler plugin
val standaloneCount = count() // error@23: This SQL operation requires the sqala compiler plugin

// Rendering or executing an already constructed query needs no plugin.
fun render(rows: Query<A>) = rows.distinct().take(2).drop(1).plan().render()
