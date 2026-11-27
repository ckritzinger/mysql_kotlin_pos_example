package com.example.pos

import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.crud.CrudEntry
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow

/** Connects PowerSync to the API: its tokens for the PowerSync Service, its POST /api/sales for uploads. */
class PosConnector(private val api: Api) : PowerSyncBackendConnector() {
    /**
     * The latest write the API refused for good, until the cashier dismisses it.
     * Production: this is lost if the app restarts first. Keep it in a local-only table.
     */
    val rejection = MutableStateFlow<String?>(null)

    // Production: this calls the API on every connect, so an API outage also blocks the PowerSync
    // connection. Cache the token until it expires.
    override suspend fun fetchCredentials() =
        PowerSyncCredentials(endpoint = POWERSYNC_URL, token = api.fetchToken().token)

    /**
     * Uploads the oldest local transaction: a sale or a refund, plus its lines. The SDK calls this whenever
     * there are local writes, and again (after a delay) if it throws.
     */
    override suspend fun uploadData(database: PowerSyncDatabase) {
        val tx = database.getNextCrudTransaction() ?: return
        val sale = tx.crud.first { it.table == "sales" } // the app only ever inserts
        val lines = tx.crud.filter { it.table == "sale_lines" }
        try {
            api.postSale(
                SaleRequest(
                    id = sale.id, kind = sale["kind"]!!, soldAt = sale["sold_at"], total = sale["total"]!!.toDouble(),
                    originalSaleId = sale["original_sale_id"],
                    lines = lines.map { SaleLine(it.id, it["product_id"]!!, it["qty"]!!.toInt(), it["unit_price"]!!.toDouble()) },
                ),
            )
        } catch (e: ClientRequestException) {
            if (e.response.status == HttpStatusCode.Unauthorized) throw e // already retried with a new token; try later
            // Any other 4xx: the API will never accept this one. Drop it so later sales aren't stuck behind it.
            // The local rows go away at the next sync, and the server's state shows instead.
            rejection.value = "${sale["kind"]!!.replaceFirstChar { it.uppercase() }} not saved. ${e.response.body<ApiError>().error}"
        }
        // No network, a timeout or a 5xx throws above, so this isn't reached: the SDK retries the whole transaction.
        tx.complete(null)
    }
}

private operator fun CrudEntry.get(column: String) = opData?.get(column)
