package openchat.server

import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import openchat.contracts.ApiVersions
import openchat.contracts.OpenchatJson
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.AccountProfileView
import openchat.contracts.model.Gender as ContractGender
import openchat.contracts.model.Source as ContractSource
import openchat.contracts.model.UpdateAccountProfileRequest
import openchat.core.account.AccountProfile
import openchat.core.account.AccountProfileService
import openchat.core.account.ProfileFieldPatch
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.WritePipeline
import openchat.core.media.MediaAccessDeniedException
import openchat.core.media.MediaService

/**
 * `/api/app/v1` + `/api/agent/v1` 资料读写 HTTP 层（KI-007 / FG-04 / CT-04 / CT-21）。
 *
 * 判据锚点：
 * - **只能读写调用者自身资料**：路径是 `accounts/me/profile`，不带 account_id——账号恒取自
 *   认证后的 `caller.accountId`，不存在任何读写他人资料的入口，水平越权从形状上不可能
 *   （SEC-012 / SEC-015 / H05）；
 * - **能力对等**（R06 / 手册 2.12 / CT-21）：App 面与 Agent 面同一实现 [accountProfileV1]，
 *   差异只在认证适配层；账号类型不改变任何字段约束（SEC-023）；
 * - **事件**：写面走 [executeStandardWrite] 八步管线（幂等 / 限流 / 审计 / 序号），
 *   领域层 `updateInWrite` 与 `account.profile_updated`（既有登记）同事务，
 *   接收面 = 账号自身（D-A-110）；
 * - **头像只引用媒体 ID**：本层只校验「本人自有且 available 的图片」，越权 / 不存在 / 不可用
 *   一律同形 OCH-3001（[MediaAccessDeniedException]，不暴露资源存在性，D-A-067）；
 * - **零新增错误码**：display_name 空白 OCH-1007（领域既有），头像越权 OCH-3001（领域既有），
 *   乐观并发冲突 OCH-4001（[RouteInputException] 显式携带）。
 */
private const val PROFILE_API_VERSION = "v1"

/** App 面入口（设备会话 + Agent 凭证完整解析）。 */
fun Route.accountProfileAppV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    profiles: AccountProfileService,
    media: MediaService,
) = accountProfileV1(ApiVersions.APP_V1, pipeline, rateLimiter, authResolver, profiles, media)

/** Agent 面入口：与 App 面同一实现（R06 / 手册 2.12），仅 Agent 凭证。 */
fun Route.accountProfileAgentV1(
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    profiles: AccountProfileService,
    media: MediaService,
) = accountProfileV1(ApiVersions.AGENT_V1, pipeline, rateLimiter, authResolver, profiles, media)

private fun Route.accountProfileV1(
    apiPath: String,
    pipeline: WritePipeline,
    rateLimiter: RateLimiter,
    authResolver: CallerAuthResolver,
    profiles: AccountProfileService,
    media: MediaService,
) {
    route(apiPath) {

        // ---- GET /accounts/me/profile：读取自身资料 ----
        get("/accounts/me/profile") {
            call.executeStandardRead(
                authResolver = authResolver,
                allowedQueryParams = emptySet(),
                limitDefault = 1,
                limitMax = 1,
                cursorCodec = OpaqueCursorCodec("account-profile".toByteArray()),
                resultSerializer = AccountProfileView.serializer(),
            ) { caller, _ ->
                profiles.byId(caller.accountId).toView(
                    username = profiles.usernameOf(caller.accountId),
                    accountNo = profiles.accountNoOf(caller.accountId),
                ) to { this }
            }
        }

        // ---- PATCH /accounts/me/profile：更新自身资料 ----
        patch("/accounts/me/profile") {
            try {
                val rawText = try {
                    call.receiveText()
                } catch (exc: CancellationException) {
                    throw exc
                } catch (_: Exception) {
                    throw RouteInputException("请求体缺失或不可读", OchErrorCode.OCH_1001)
                }
                if (rawText.isBlank()) {
                    throw RouteInputException("请求体缺失（必填 JSON 对象）", OchErrorCode.OCH_1001)
                }
                val (body, rawObj) = try {
                    OpenchatJson.decodeFromString(UpdateAccountProfileRequest.serializer(), rawText) to
                        OpenchatJson.parseToJsonElement(rawText).jsonObject
                } catch (exc: SerializationException) {
                    throw RouteInputException("请求体 JSON 字段或格式非法: ${exc.message}", OchErrorCode.OCH_1007)
                } catch (exc: IllegalArgumentException) {
                    throw RouteInputException("请求体必须为 JSON 对象: ${exc.message}", OchErrorCode.OCH_1007)
                }

                fun <T> patchIfPresent(key: String, value: T?): ProfileFieldPatch<T> =
                    if (rawObj.containsKey(key)) ProfileFieldPatch.Set(value) else ProfileFieldPatch.Unchanged

                call.executeStandardWrite(
                    pipeline = pipeline,
                    rateLimiter = rateLimiter,
                    endpoint = "PATCH $apiPath/accounts/me/profile",
                    pathVersion = PROFILE_API_VERSION,
                    paramFields = listOf(
                        "display_name",
                        "avatar_media_id",
                        "signature",
                        "bio",
                        "cover_media_id",
                        "gender",
                        "birthday",
                        "region",
                        "occupation",
                        "website",
                        "tags",
                        "expected_row_version",
                    ),
                    paramsDigestSeed = "profile:" + listOf(
                        body.displayName ?: "\u0000",
                        if (rawObj.containsKey("avatar_media_id")) body.avatarMediaId ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("signature")) body.signature ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("bio")) body.bio ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("cover_media_id")) body.coverMediaId ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("gender")) body.gender?.name ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("birthday")) body.birthday ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("region")) body.region ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("occupation")) body.occupation ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("website")) body.website ?: "<null>" else "\u0000",
                        if (rawObj.containsKey("tags")) body.tags?.joinToString(",") ?: "<null>" else "\u0000",
                        body.expectedRowVersion?.toString() ?: "\u0000",
                    ).joinToString("|"),
                    resultSerializer = AccountProfileView.serializer(),
                ) { context ->
                    // 头像与封面图引用守卫（同形拒绝不暴露存在性）：必须本人自有 + 已受理 + 图片
                    body.avatarMediaId?.let { mediaId ->
                        requireOwnedAvailableImage(media, mediaId, context.caller.accountId)
                    }
                    body.coverMediaId?.let { coverId ->
                        requireOwnedAvailableImage(media, coverId, context.caller.accountId)
                    }
                    val updated = profiles.updateInWrite(
                        connection = context.connection,
                        accountId = context.caller.accountId,
                        displayName = body.displayName,
                        avatarMediaId = body.avatarMediaId,
                        signature = body.signature,
                        bio = body.bio,
                        source = context.caller.source,
                        credentialId = context.caller.credentialRef,
                        expectedRowVersion = body.expectedRowVersion,
                        writeServerSeq = context.serverSeq,
                        traceId = context.requestId,
                        now = context.now,
                        avatarPatch = patchIfPresent("avatar_media_id", body.avatarMediaId),
                        signaturePatch = patchIfPresent("signature", body.signature),
                        bioPatch = patchIfPresent("bio", body.bio),
                        coverMediaPatch = patchIfPresent("cover_media_id", body.coverMediaId),
                        genderPatch = patchIfPresent("gender", body.gender?.name?.lowercase()),
                        birthdayPatch = patchIfPresent("birthday", body.birthday),
                        regionPatch = patchIfPresent("region", body.region),
                        occupationPatch = patchIfPresent("occupation", body.occupation),
                        websitePatch = patchIfPresent("website", body.website),
                        tagsPatch = patchIfPresent("tags", body.tags),
                    )
                    updated.toView(
                        username = profiles.usernameOf(context.caller.accountId),
                        accountNo = profiles.accountNoOf(context.caller.accountId),
                    )
                }
            } catch (exc: Throwable) {
                call.respondMappedError(exc)
            }
        }
    }
}

/**
 * 头像媒体守卫：只接受**本人自有且 available 的图片**。
 * 不存在 / 非本人 / 非图片 / 未完成上传一律同形 OCH-3001（复用领域既有的
 * [MediaAccessDeniedException]，不新增错误码，也不暴露资源是否存在）。
 */
private fun requireOwnedAvailableImage(media: MediaService, mediaId: String, accountId: String) {
    val asset = media.byIdOrNull(mediaId)
        ?: throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
    if (asset.ownerAccountId != accountId || asset.status != "available" || asset.mediaType != "image") {
        throw MediaAccessDeniedException("媒体资源不可访问: $mediaId")
    }
}

/** 领域资料 → 契约视图。 */
private fun AccountProfile.toView(
    username: String? = null,
    accountNo: String? = null,
): AccountProfileView = AccountProfileView(
    accountId = accountId,
    accountNo = accountNo,
    displayName = displayName,
    username = username,
    avatarMediaId = avatarMediaId,
    signature = signature,
    bio = bio,
    coverMediaId = coverMediaId,
    gender = gender?.let { raw -> ContractGender.entries.firstOrNull { it.name.lowercase() == raw } },
    birthday = birthday,
    region = region,
    occupation = occupation,
    website = website,
    tags = tags,
    profileVersion = profileVersion,
    source = ContractSource.entries.firstOrNull { it.name.lowercase() == source }
        ?: throw RouteInputException("source 取值非法（契约登记枚举）: $source", OchErrorCode.OCH_1007),
    createdAt = createdAt,
    updatedAt = updatedAt,
    rowVersion = rowVersion,
)
