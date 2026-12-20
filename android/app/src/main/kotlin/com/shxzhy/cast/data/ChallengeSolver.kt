package com.shxzhy.cast.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.altcha.altcha.v2.Altcha

object ChallengeSolver {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchAndSolve(serverBaseUrl: String, client: OkHttpClient = HttpClients.http): String {
        return withContext(Dispatchers.IO) {
            val base = CastPreferences.normalizeServerUrl(serverBaseUrl)
            require(base.isNotEmpty()) { "服务器地址未配置" }

            val info = fetchSystemInfo(base, client)
            if (!info.challengeEnabled) {
                return@withContext ""
            }

            val req = Request.Builder()
                .url("$base/api/cast/challenge")
                .header("Cache-Control", "no-store")
                .get()
                .build()

            val bodyText = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("获取连接校验失败 (HTTP ${resp.code})")
                }
                resp.body?.string() ?: throw IllegalStateException("服务器响应为空")
            }

            val challengeDto = json.decodeFromString<AltchaChallengeDto>(bodyText)
            withContext(Dispatchers.Default) {
                solve(challengeDto)
            }
        }
    }

    private fun fetchSystemInfo(base: String, client: OkHttpClient): SystemInfo {
        val req = Request.Builder()
            .url("$base/api/system/info")
            .header("Accept", "application/json")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val parsed = json.decodeFromString<ApiResponse<SystemInfo>>(raw)
                parsed.data ?: SystemInfo()
            }
        }.getOrDefault(SystemInfo())
    }

    private fun solve(dto: AltchaChallengeDto): String {
        val params = dto.parameters
        val challenge = Altcha.Challenge(
            Altcha.ChallengeParameters(
                params.algorithm,
                params.nonce,
                params.salt,
                params.cost,
                params.keyLength,
                params.keyPrefix,
                params.keySignature,
                params.memoryCost,
                params.parallelism,
                params.expiresAt,
                null,
            ),
            dto.signature,
        )

        val solution = Altcha.solveChallenge(challenge, Altcha.pbkdf2())
            ?: throw IllegalStateException("人机挑战校验求解失败，请重试")

        val payload = AltchaPayloadDto(
            challenge = dto,
            solution = AltchaSolutionDto(
                counter = solution.counter(),
                derivedKey = solution.derivedKey(),
                time = solution.time(),
            ),
        )
        val encoded = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(encoded, Base64.NO_WRAP)
    }
}
