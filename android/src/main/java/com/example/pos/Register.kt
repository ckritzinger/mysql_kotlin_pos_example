package com.example.pos

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The register's state, loaded from the API. */
class Register(private val api: Api, private val scope: CoroutineScope) {
    val terminalId = api.terminalId
    var products by mutableStateOf(listOf<Product>()); private set
    var sales by mutableStateOf(listOf<Sale>()); private set
    val cart = mutableStateListOf<Product>() // one entry per item
    var message by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false); private set

    fun refresh() = run { load() }

    fun charge() = run {
        val lines = cart.groupingBy { it }.eachCount().map { (p, qty) -> SaleLine(p.id, qty, p.price) }
        api.postSale(SaleRequest("sale", total(cart), lines = lines))
        cart.clear()
        load()
    }

    fun refund(sale: Sale) = run {
        api.postSale(SaleRequest("refund", sale.total, originalSaleId = sale.id, lines = emptyList()))
        load()
    }

    private suspend fun load() {
        products = api.products()
        sales = api.sales()
    }

    private fun run(action: suspend () -> Unit) {
        scope.launch {
            busy = true
            message = null
            try {
                action()
            } catch (e: ClientRequestException) {
                // The server said no (e.g. a refund of a refunded sale): show why, then show what's true now.
                message = e.response.body<ApiError>().error
                runCatching { load() }
            } catch (e: Exception) {
                message = "Couldn't reach the server. Check your connection and try again."
            } finally {
                busy = false
            }
        }
    }
}

fun total(cart: List<Product>) = Math.round(cart.sumOf { it.price } * 100) / 100.0
