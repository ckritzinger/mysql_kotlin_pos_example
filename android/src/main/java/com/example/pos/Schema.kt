package com.example.pos

import com.powersync.db.schema.Column
import com.powersync.db.schema.Schema
import com.powersync.db.schema.Table

const val POWERSYNC_URL = "http://10.0.2.2:8090"

// The local tables PowerSync keeps in sync: only the columns the app reads. Every table has a text `id`.
// MySQL DECIMAL arrives as a number, so money columns are `real`.
val AppSchema = Schema(
    Table("products", listOf(Column.text("sku"), Column.text("name"), Column.real("price"))),
    Table(
        "sales",
        listOf(
            Column.text("terminal_id"), Column.text("sold_at"), Column.real("total"), Column.text("kind"),
            Column.text("original_sale_id"),
        ),
    ),
    Table(
        "sale_lines",
        listOf(Column.text("sale_id"), Column.text("product_id"), Column.integer("qty"), Column.real("unit_price")),
    ),
)
