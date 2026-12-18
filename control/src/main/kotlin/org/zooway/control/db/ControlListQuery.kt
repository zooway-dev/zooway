package org.zooway.control.db

import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.listPage(page: ControlListPage, countSql: String, rowsSql: String, args: List<Any> = emptyList()): Map<String, Any> {
    val total = queryForObject(countSql, Long::class.java, *args.toTypedArray())!!
    val items = if (page.offset >= total) emptyList() else queryForList("$rowsSql LIMIT ? OFFSET ?", *(args + listOf(page.size,page.offset)).toTypedArray())
    return page.result(items.map(::controlRow), total)
}
