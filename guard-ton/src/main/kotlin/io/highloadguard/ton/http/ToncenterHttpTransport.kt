package io.highloadguard.ton.http

import io.highloadguard.model.QueryId
import io.highloadguard.ton.RateLimitException
import io.highloadguard.ton.TonNetworkTimeoutException
import io.highloadguard.ton.TonTransport
import io.highloadguard.ton.TonTransportException
import io.highloadguard.ton.cell.BocDeserializer
import io.highloadguard.ton.cell.BocSerializer
import io.highloadguard.ton.cell.CellBuilder
import io.highloadguard.ton.cell.CellSlice
import io.highloadguard.ton.crypto.TonAddress
import kotlinx.coroutines.future.await
import java.math.BigInteger
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration

enum class TonApiVersion {
    V2,
    V3,
}

data class ToncenterConfig(
    val baseUrl: String,
    val apiKey: String? = null,
    val apiVersion: TonApiVersion = TonApiVersion.V2,
    val connectTimeoutMs: Long = 5_000L,
    val requestTimeoutMs: Long = 10_000L,
    val defaultRateLimitRetryMs: Long = 3_000L,
    val userAgent: String = "highload-v3-guard/0.3",
) {
    init {
        require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
        require(connectTimeoutMs > 0L) { "connectTimeoutMs must be > 0" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be > 0" }
        require(defaultRateLimitRetryMs > 0L) { "defaultRateLimitRetryMs must be > 0" }
    }
}

class ToncenterHttpTransport(
    private val config: ToncenterConfig,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(config.connectTimeoutMs))
        .build(),
) : TonTransport {

    private val base = config.baseUrl.trimEnd('/')

    override suspend fun sendBoc(bocBase64: String) {
        val (url, body) = when (config.apiVersion) {
            TonApiVersion.V2 -> "$base/sendBoc" to """{"boc":${MinimalJson.escape(bocBase64)}}"""
            TonApiVersion.V3 -> "$base/message" to """{"boc":${MinimalJson.escape(bocBase64)}}"""
        }
        val resp = postJson(url, body)
        if (config.apiVersion == TonApiVersion.V2) {
            val obj = parseJsonObject(resp, "sendBoc")
            if (obj["ok"] == false) {
                throw TonTransportException("Toncenter v2 sendBoc rejected: ${obj["error"]}")
            }
        }
    }

    override suspend fun isQueryProcessed(walletAddress: String, queryId: QueryId): Boolean {
        val body = when (config.apiVersion) {
            TonApiVersion.V2 -> {
                """{"address":${MinimalJson.escape(walletAddress)},"method":"processed?","stack":[["num","${queryId.rawValue}"],["num","-1"]]}"""
            }
            TonApiVersion.V3 -> {
                """{"address":${MinimalJson.escape(walletAddress)},"method":"processed?","stack":[{"type":"num","value":"${queryId.rawValue}"},{"type":"num","value":"-1"}]}"""
            }
        }
        val resp = postJson("$base/runGetMethod", body)
        val root = parseJsonObject(resp, "runGetMethod(processed?)")
        val stack = extractRunGetMethodStack(root, "processed?")

        if (stack.isEmpty()) throw TonTransportException("Empty stack from processed?")
        val topNum = extractStackNum(stack[0])
        return topNum != BigInteger.ZERO
    }

    override suspend fun getWalletBalanceNano(walletAddress: String): Long {
        val encodedAddr = URLEncoder.encode(walletAddress, StandardCharsets.UTF_8)
        return when (config.apiVersion) {
            TonApiVersion.V2 -> {
                val resp = getJson("$base/getAddressBalance?address=$encodedAddr")
                val root = parseJsonObject(resp, "getAddressBalance")
                if (root["ok"] == false) {
                    throw TonTransportException("getAddressBalance failed: ${root["error"]}")
                }
                val raw = root["result"]?.toString()?.trim()
                    ?: throw TonTransportException("Missing result in getAddressBalance response")
                raw.toLongOrNull()
                    ?: throw TonTransportException("Invalid balance in getAddressBalance response: $raw")
            }
            TonApiVersion.V3 -> {
                val resp = getJson("$base/account?address=$encodedAddr")
                val root = parseJsonObject(resp, "v3 account")
                val rawBalance = root["balance"] ?: return 0L
                val raw = rawBalance.toString().trim()
                if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return 0L
                raw.toLongOrNull()
                    ?: throw TonTransportException("Invalid balance in v3 account response: $raw")
            }
        }
    }

    override suspend fun resolveJettonWalletAddress(ownerAddress: String, jettonMasterAddress: String): String {
        val ownerCell = CellBuilder().storeAddress(TonAddress.parse(ownerAddress)).build()
        val ownerBoc = BocSerializer.toBocBase64(ownerCell, hasCrc32 = false)

        val body = when (config.apiVersion) {
            TonApiVersion.V2 -> {
                """{"address":${MinimalJson.escape(jettonMasterAddress)},"method":"get_wallet_address","stack":[["tvm.Slice",${MinimalJson.escape(ownerBoc)}]]}"""
            }
            TonApiVersion.V3 -> {
                """{"address":${MinimalJson.escape(jettonMasterAddress)},"method":"get_wallet_address","stack":[{"type":"slice","value":${MinimalJson.escape(ownerBoc)}}]}"""
            }
        }
        val resp = postJson("$base/runGetMethod", body)
        val root = parseJsonObject(resp, "runGetMethod(get_wallet_address)")
        val stack = extractRunGetMethodStack(root, "get_wallet_address")

        val first = stack.firstOrNull() ?: throw TonTransportException("Empty stack in get_wallet_address")
        val rawSlice = extractStackString(first)
            ?: throw TonTransportException("Cannot extract address from get_wallet_address stack: $first")
        // some API proxies return user-friendly address directly; otherwise decode BOC slice
        if (TonAddress.isValid(rawSlice)) return rawSlice
        return decodeAddressFromBocSlice(rawSlice)
    }

    private fun parseJsonObject(resp: String, context: String): Map<String, Any?> {
        val parsed = try {
            MinimalJson.parse(resp)
        } catch (e: Exception) {
            throw TonTransportException("Malformed JSON in $context response: ${e.message}", e)
        }
        return MinimalJson.asObject(parsed)
            ?: throw TonTransportException("Expected JSON object in $context response")
    }

    private fun extractRunGetMethodStack(root: Map<String, Any?>, methodName: String): List<Any?> {
        return when (config.apiVersion) {
            TonApiVersion.V2 -> {
                if (root["ok"] == false) {
                    throw TonTransportException("Toncenter v2 runGetMethod($methodName) failed: ${root["error"]}")
                }
                val result = MinimalJson.asObject(root["result"])
                    ?: throw TonTransportException("Missing result in runGetMethod($methodName) response")
                val exitCode = (result["exit_code"] as? Number)?.toInt() ?: -1
                if (exitCode != 0) {
                    throw TonTransportException("$methodName returned exit_code=$exitCode")
                }
                MinimalJson.asArray(result["stack"])
            }
            TonApiVersion.V3 -> {
                val exitCode = (root["exit_code"] as? Number)?.toInt() ?: -1
                if (exitCode != 0) {
                    throw TonTransportException("$methodName returned exit_code=$exitCode")
                }
                MinimalJson.asArray(root["stack"])
            }
        } ?: throw TonTransportException("Missing stack in runGetMethod($methodName) response")
    }

    private fun decodeAddressFromBocSlice(bocBase64: String): String {
        return try {
            val cell = BocDeserializer.fromBocBase64(bocBase64)
            val address = CellSlice(cell).loadAddress()
                ?: throw TonTransportException("get_wallet_address returned empty address (addr_none)")
            address.toUserFriendly(bounceable = true)
        } catch (e: TonTransportException) {
            throw e
        } catch (e: Exception) {
            throw TonTransportException("Failed to decode jetton wallet address BOC: ${e.message}", e)
        }
    }

    private fun extractStackNum(entry: Any?): BigInteger {
        return when (entry) {
            is List<*> -> parseTonNumber(entry.getOrNull(1)?.toString() ?: "0")
            is Map<*, *> -> parseTonNumber(entry["value"]?.toString() ?: "0")
            else -> throw TonTransportException("Unexpected stack entry: $entry")
        }
    }

    private fun extractStackString(entry: Any?): String? {
        return when (entry) {
            is List<*> -> {
                val second = entry.getOrNull(1)
                when (second) {
                    is Map<*, *> -> second["bytes"]?.toString()
                    else -> second?.toString()
                }
            }
            is Map<*, *> -> entry["value"]?.toString()
            else -> null
        }
    }

    private fun parseTonNumber(raw: String): BigInteger {
        val s = raw.trim()
        return try {
            when {
                s.startsWith("-0x", ignoreCase = true) -> BigInteger(s.substring(3), 16).negate()
                s.startsWith("0x", ignoreCase = true) -> BigInteger(s.substring(2), 16)
                else -> BigInteger(s)
            }
        } catch (e: NumberFormatException) {
            throw TonTransportException("Invalid TON stack number: $raw", e)
        }
    }

    private suspend fun postJson(url: String, jsonBody: String): String {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(config.requestTimeoutMs))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", config.userAgent)
            .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
        config.apiKey?.takeIf { it.isNotBlank() }?.let { builder.header("X-API-Key", it) }
        return execute(builder.build())
    }

    private suspend fun getJson(url: String): String {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(config.requestTimeoutMs))
            .header("Accept", "application/json")
            .header("User-Agent", config.userAgent)
            .GET()
        config.apiKey?.takeIf { it.isNotBlank() }?.let { builder.header("X-API-Key", it) }
        return execute(builder.build())
    }

    private suspend fun execute(request: HttpRequest): String {
        val response: HttpResponse<String> = try {
            httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        } catch (e: HttpTimeoutException) {
            throw TonNetworkTimeoutException("HTTP request timed out: ${request.uri()}", e)
        } catch (e: ConnectException) {
            throw TonNetworkTimeoutException("HTTP connect failed: ${request.uri()}", e)
        } catch (e: Exception) {
            val cause = e.cause
            if (cause is HttpTimeoutException || cause is ConnectException) {
                throw TonNetworkTimeoutException("HTTP network timeout: ${request.uri()}", cause)
            }
            throw TonTransportException("HTTP transport error calling ${request.uri()}: ${e.message}", e)
        }

        val status = response.statusCode()
        if (status == 429) {
            val retryAfterMs = parseRetryAfterMs(response) ?: config.defaultRateLimitRetryMs
            throw RateLimitException(retryAfterMs, "HTTP 429 from ${request.uri()}")
        }
        if (status == 504 || status == 408) {
            throw TonNetworkTimeoutException("HTTP $status timeout from ${request.uri()}")
        }
        if (status !in 200..299) {
            throw TonTransportException("HTTP $status from ${request.uri()}: ${response.body().take(300)}")
        }
        return response.body()
    }

    private fun parseRetryAfterMs(response: HttpResponse<String>): Long? {
        val header = response.headers().firstValue("Retry-After").orElse(null) ?: return null
        val seconds = header.trim().toLongOrNull() ?: return null
        return maxOf(1L, seconds) * 1000L
    }
}
