package com.example.pos

import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.ResponseEntity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

// Stands in for terminal enrollment: any terminal that asks gets a token, and every terminal is in
// this one store. A real API only issues tokens to enrolled terminals and looks up their store.
const val STORE_ID = "11111111-1111-4111-8111-111111111111"

@Configuration
class AuthConfig {
    /** Signs the API's RS256 tokens. Generated on first start and kept in /keys, so tokens survive a restart. */
    @Bean
    fun signingKey(@Value("\${pos.key-file}") path: String): RSAKey {
        val file = File(path)
        if (!file.exists()) {
            file.parentFile.mkdirs()
            file.writeText(RSAKeyGenerator(2048).keyID("pos-api-1").generate().toJSONString())
        }
        return RSAKey.parse(file.readText())
    }

    @Bean
    fun jwtEncoder(key: RSAKey): JwtEncoder = NimbusJwtEncoder(ImmutableJWKSet(JWKSet(key)))

    @Bean
    fun jwtDecoder(key: RSAKey): JwtDecoder =
        NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).build()
            .apply { setJwtValidator(JwtValidators.createDefaultWithIssuer("pos-api")) }

    @Bean
    fun security(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests {
            it.requestMatchers("/api/auth/token", "/.well-known/jwks.json").permitAll().anyRequest().authenticated()
        }
        .oauth2ResourceServer { it.jwt { } }
        .csrf { it.disable() }
        .build()
}

@RestController
class AuthController(private val encoder: JwtEncoder, private val key: RSAKey) {
    data class TokenRequest(val terminalId: String?)

    @PostMapping("/api/auth/token")
    fun token(@RequestBody r: TokenRequest): ResponseEntity<Any> {
        val terminalId = r.terminalId?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: return error(400, "terminal_id is required (at most 64 characters).")
        val now = Instant.now()
        val claims = JwtClaimsSet.builder()
            .issuer("pos-api").audience(listOf("pos-api"))
            .subject(terminalId).claim("store_id", STORE_ID)
            .issuedAt(now).expiresAt(now.plus(1, ChronoUnit.HOURS))
            .build()
        val header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.keyID).build()
        val token = encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue
        return ResponseEntity.ok(mapOf("token" to token, "expires_at" to claims.expiresAt, "store_id" to STORE_ID))
    }

    /** The public half of the signing key. */
    @GetMapping("/.well-known/jwks.json")
    fun jwks(): Map<String, Any> = JWKSet(key).toJSONObject()
}

fun error(status: Int, message: String): ResponseEntity<Any> = ResponseEntity.status(status).body(mapOf("error" to message))
