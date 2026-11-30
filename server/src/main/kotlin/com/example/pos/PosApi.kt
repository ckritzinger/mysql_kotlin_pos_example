package com.example.pos

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import com.fasterxml.jackson.annotation.JsonFormat
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

@SpringBootApplication
class PosApi

fun main(args: Array<String>) {
    runApplication<PosApi>(*args)
}

data class Product(val id: String, val sku: String, val name: String, val price: BigDecimal)

data class Sale(
    val id: String, val terminalId: String,
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'") val soldAt: LocalDateTime, // stored as UTC
    val total: BigDecimal, val kind: String,
    val originalSaleId: String?, val items: Int?, val refunded: Boolean,
)

data class SaleLine(val id: String? = null, val productId: String, val qty: Int, val unitPrice: BigDecimal)

// id and sold_at come from the device. Old app versions don't send them.
data class SaleRequest(
    val id: String? = null, val kind: String = "sale", val soldAt: Instant? = null, val total: BigDecimal,
    val originalSaleId: String? = null, val lines: List<SaleLine> = emptyList(),
)

@RestController
class PosController(private val jdbc: JdbcClient) {
    @GetMapping("/api/products")
    fun products() =
        jdbc.sql("SELECT id, sku, name, price FROM products WHERE active ORDER BY name")
            .query(Product::class.java).list()

    /** The store's most recent sales and refunds, from every terminal. */
    @GetMapping("/api/sales")
    fun sales(@AuthenticationPrincipal jwt: Jwt) =
        jdbc.sql(
            """
            SELECT s.id, s.terminal_id, s.sold_at, s.total, s.kind, s.original_sale_id,
                   (SELECT SUM(qty) FROM sale_lines l WHERE l.sale_id = s.id) AS items,
                   EXISTS (SELECT 1 FROM sales r WHERE r.original_sale_id = s.id) AS refunded
            FROM sales s WHERE s.store_id = ? ORDER BY s.sold_at DESC LIMIT 20
            """,
        ).param(jwt.getClaimAsString("store_id")).query(Sale::class.java).list()

    /**
     * Records a sale or a refund. A sale is always accepted: the money has already changed hands.
     * The business rule lives here, on the server: a sale can only be refunded once.
     * Safe to repeat: a device that sends its own sale ID gets 200 for a sale that's already here.
     */
    @PostMapping("/api/sales")
    // READ COMMITTED: the refund count below sees a refund committed while this request waited for the lock.
    // (MySQL's default, REPEATABLE READ, would read a snapshot taken by the repeat check, before the wait.)
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun create(@RequestBody r: SaleRequest, @AuthenticationPrincipal jwt: Jwt): ResponseEntity<Any> {
        val storeId = jwt.getClaimAsString("store_id")
        // Production: validate the request (kind, lines, quantities, and a refund's total against the sale).

        // Uploads are retried (e.g. the connection dropped after we committed), so the same sale can arrive
        // twice. If we already have it, say so before any business rule: a retried refund isn't a second refund.
        // Production: if the existing sale belongs to another store or terminal, return 400 instead.
        if (r.id != null && jdbc.sql("SELECT COUNT(*) FROM sales WHERE id = ?").param(r.id).query(Int::class.java).single() > 0) {
            return ResponseEntity.ok(mapOf("id" to r.id))
        }
        val id = r.id ?: jdbc.sql("SELECT UUID()").query(String::class.java).single()
        if (r.kind == "refund") {
            // FOR UPDATE locks the original sale, so two refunds of it queue here instead of both passing the check.
            jdbc.sql("SELECT id FROM sales WHERE id = ? AND store_id = ? FOR UPDATE")
                .params(listOf(r.originalSaleId, storeId)).query(String::class.java).optional()
                .orElse(null) ?: return error(404, "Sale not found.")
            // Another refund, not this one: a copy of this request may have got in while we waited for the lock.
            val refunded = jdbc.sql("SELECT COUNT(*) FROM sales WHERE original_sale_id = ? AND id <> ?")
                .params(listOf(r.originalSaleId, id)).query(Int::class.java).single() > 0
            if (refunded) return error(409, "This sale was already refunded.")
        }
        // The time the sale was rung up, which can be hours before the upload. Stored as UTC.
        // Production: check it against the server clock; a device with a wrong clock sends a wrong time.
        val soldAt = r.soldAt?.let { LocalDateTime.ofInstant(it, ZoneOffset.UTC) }
        try {
            jdbc.sql(
                "INSERT INTO sales (id, store_id, terminal_id, sold_at, total, kind, original_sale_id) " +
                    "VALUES (?, ?, ?, COALESCE(?, UTC_TIMESTAMP(3)), ?, ?, ?)",
            ).params(listOf(id, storeId, jwt.subject, soldAt, r.total, r.kind, r.originalSaleId)).update()
        } catch (e: DuplicateKeyException) {
            return ResponseEntity.ok(mapOf("id" to id)) // a copy of this request, sent at the same time, got in first
        }
        for (line in r.lines) {
            jdbc.sql(
                "INSERT INTO sale_lines (id, sale_id, store_id, product_id, qty, unit_price) " +
                    "VALUES (COALESCE(?, UUID()), ?, ?, ?, ?, ?)",
            ).params(listOf(line.id, id, storeId, line.productId, line.qty, line.unitPrice)).update()
        }
        return ResponseEntity.status(201).body(mapOf("id" to id))
    }
}
