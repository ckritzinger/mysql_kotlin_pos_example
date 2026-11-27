package com.example.pos

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy

const val API_URL = "http://10.0.2.2:8081" // the emulator's address for this computer

@Serializable data class Product(val id: String, val sku: String, val name: String, val price: Double)

@Serializable data class Sale(
    val id: String, val terminalId: String, val soldAt: String, val total: Double, val kind: String,
    val items: Int? = null, val refunded: Boolean = false,
)

@Serializable data class SaleLine(val productId: String, val qty: Int, val unitPrice: Double)

@Serializable data class SaleRequest(
    val kind: String, val total: Double, val originalSaleId: String? = null, val lines: List<SaleLine>,
)

@Serializable class Token(val token: String)

@Serializable class ApiError(val error: String)

/** Every call to the API. Gets a token on first use, and a new one on a 401. */
class Api(val terminalId: String) {
    @OptIn(ExperimentalSerializationApi::class)
    private val http = HttpClient(OkHttp) {
        expectSuccess = true // 4xx and 5xx throw
        install(HttpTimeout) { requestTimeoutMillis = 15_000 }
        install(ContentNegotiation) {
            json(Json { namingStrategy = JsonNamingStrategy.SnakeCase; ignoreUnknownKeys = true })
        }
        defaultRequest { url(API_URL); contentType(ContentType.Application.Json) }
    }
    private var token: String? = null

    suspend fun fetchToken(): Token =
        http.post("/api/auth/token") { setBody(mapOf("terminal_id" to terminalId)) }.body<Token>()
            .also { token = it.token }

    suspend fun products(): List<Product> = withToken { http.get("/api/products") { bearerAuth(it) } }.body()

    suspend fun sales(): List<Sale> = withToken { http.get("/api/sales") { bearerAuth(it) } }.body()

    suspend fun postSale(sale: SaleRequest) {
        withToken { http.post("/api/sales") { bearerAuth(it); setBody(sale) } }
    }

    private suspend fun withToken(call: suspend (String) -> HttpResponse): HttpResponse =
        try {
            call(token ?: fetchToken().token)
        } catch (e: ClientRequestException) {
            if (e.response.status != HttpStatusCode.Unauthorized) throw e
            call(fetchToken().token) // expired: once more with a new token
        }
}
