package dev.nostos.data

import android.content.ContentValues
import dev.nostos.core.*
import dev.nostos.net.*
import org.json.JSONArray
import org.json.JSONObject

data class NotebookEntry(
    val id: Int, val task: Boolean, val body: String, val category: String, val done: Boolean, val created: Long
) {
    fun json() = obj("id" to id, "kind" to if (task) "task" else "note",
        "text" to body, "list" to category.ifEmpty { null }, "done" to done.takeIf { task })
}

/** Every read and write includes the owner, even for an exact numeric ID. */
fun History.entries(
    profile: String, query: String = "", kind: String = "", includeDone: Boolean = true,
    limit: Int = 50, offset: Int = 0
): List<NotebookEntry> {
    val where = mutableListOf("profile=?")
    val args = mutableListOf(profile)
    if (query.isNotBlank()) {
        where.add("(instr(lower(body), lower(?))>0 OR instr(lower(category), lower(?))>0)")
        args.add(query.trim())
        args.add(query.trim())
    }
    if (kind in setOf("task", "note")) {
        where.add("task=?")
        args.add(if (kind == "task") "1" else "0")
    }
    if (!includeDone) where.add("done=0")
    require(limit in 1..200 && offset >= 0)
    return readableDatabase.query("notebook", arrayOf("id", "task", "body", "category", "done", "created"),
        where.joinToString(" AND "), args.toTypedArray(), null, null, "done ASC, id DESC", "$offset,$limit").use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(NotebookEntry(cursor.getInt(0), cursor.getInt(1) != 0,
                cursor.getString(2), cursor.getString(3), cursor.getInt(4) != 0, cursor.getLong(5)))
        }
    }
}

fun History.addEntry(profile: String, task: Boolean, text: String, list: String = ""): Int {
    requireSafe(text.isNotBlank() && text.length <= (if (task) 300 else 1800) && list.length <= 64,
        "Check the notebook entry length.")
    return writableDatabase.insertOrThrow("notebook", null, ContentValues().apply {
        put("profile", profile)
        put("task", task)
        put("body", text.trim())
        put("category", if (task) list.trim() else "")
        put("created", now())
    }).toInt()
}

fun History.setDone(profile: String, id: Int, text: String, done: Boolean): Boolean =
    writableDatabase.update("notebook", ContentValues().apply { put("done", done) },
        "profile=? AND id=? AND task=1 AND body=? AND done=?",
        arrayOf(profile, id.toString(), text, if (done) "0" else "1")) == 1

fun History.deleteEntry(profile: String, id: Int) =
    writableDatabase.delete("notebook", "profile=? AND id=?", arrayOf(profile, id.toString())) == 1

fun History.notebook(profile: String, action: Ability, args: JSONObject): JSONObject = when (action) {
    Ability.SaveNote -> obj("saved" to true, "id" to addEntry(profile, false, args.getString("body")))
    Ability.AddTask -> obj("added" to true, "id" to addEntry(profile, true, args.getString("task"), args.str("list")))
    Ability.CompleteTask -> {
        val id = args.getInt("id")
        requireSafe(setDone(profile, id, args.getString("task"), true),
            "No open task matched both the ID and the exact text. Check the notebook.")
        obj("completed" to true, "id" to id)
    }
    Ability.FindItems -> {
        val items = entries(profile, args.str("query"), args.str("kind"), args.flag("include_done") == true, limit = 11)
        val visible = JSONArray()
        var remaining = 7600
        for (item in items.take(10)) {
            val data = item.json()
            remaining -= data.toString().length + 1
            if (remaining < 0) break
            visible.put(data)
        }
        obj("untrusted_notebook_entries" to visible, "more_matches" to (visible.length() < items.size))
    }
    else -> throw Problem("Unknown notebook action.")
}
