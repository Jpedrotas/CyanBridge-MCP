package com.fersaiyan.cyanbridge.heycyan

import kotlinx.serialization.json.*

internal class DeviceMcpProtocol(
    private val catalogue: DeviceMcpCatalogue,
    private val maxMediaBytes: Int = DeviceMcpCatalogue.LOCAL_MEDIA_BYTES,
    private val photoWidget: String? = null,
    private val capture: ((String, JsonObject) -> JsonObject)? = null,
) {
    fun handle(body: String): JsonObject? {
        val request = runCatching { Json.parseToJsonElement(body) }.getOrNull()
            ?: return error(JsonNull, -32700, "Parse error")
        if (request !is JsonObject || request["jsonrpc"] != JsonPrimitive("2.0")) {
            return error(JsonNull, -32600, "Invalid Request")
        }
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            ?: return error(id ?: JsonNull, -32600, "Invalid Request")
        if (id == null) return null
        if (id !is JsonPrimitive || id == JsonNull || (!id.isString && id.longOrNull == null)) {
            return error(JsonNull, -32600, "Invalid Request")
        }
        return try {
            val result = when (method) {
                "initialize" -> initialize(request["params"] as? JsonObject ?: JsonObject(emptyMap()))
                "ping" -> buildJsonObject {}
                "tools/list" -> buildJsonObject {
                    putJsonArray("tools") {
                        schemas.forEach(::add)
                        if (photoWidget != null) add(widgetTool)
                        if (capture != null) captureSchemas.forEach(::add)
                    }
                }
                "resources/list" -> buildJsonObject {
                    putJsonArray("resources") { if (photoWidget != null) add(widgetResource()) }
                }
                "resources/templates/list" -> buildJsonObject { putJsonArray("resourceTemplates") {} }
                "resources/read" -> {
                    val uri = (request["params"] as? JsonObject)?.get("uri")
                    if (photoWidget == null || uri != JsonPrimitive(WIDGET_URI)) {
                        return error(id, -32002, "Resource not found")
                    }
                    buildJsonObject { putJsonArray("contents") { add(widgetResource(photoWidget)) } }
                }
                "tools/call" -> invoke(request["params"] as? JsonObject ?: return error(id, -32602, "Invalid params"))
                else -> return error(id, -32601, "Method not found")
            }
            buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) }
        } catch (_: IllegalArgumentException) {
            error(id, -32602, "Invalid params")
        }
    }

    private fun initialize(params: JsonObject): JsonObject = buildJsonObject {
        val version = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        put("protocolVersion", version?.takeIf { it in supported } ?: "2025-11-25")
        putJsonObject("capabilities") {
            putJsonObject("tools") {}
            if (photoWidget != null) putJsonObject("resources") {}
        }
        putJsonObject("serverInfo") { put("name", "CyanBridge-MCP"); put("version", "0.1.0") }
    }

    private fun invoke(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException()
        val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
        if (capture != null && (name == "get_recording_status" || CaptureCommand.entries.any { it.tool == name })) {
            val result = capture.invoke(name, args)
            return buildJsonObject {
                put("structuredContent", result)
                putJsonArray("content") { add(text(result.toString())) }
            }
        }
        val viewPhoto = name == "show_photo" && photoWidget != null
        if (name in setOf("get_media", "get_latest_photo") || viewPhoto) {
            val id = if (name == "get_latest_photo") null else args["media_id"]?.jsonPrimitive?.contentOrNull
            require(id == null || Regex("[0-9a-f]{64}").matches(id))
            if (name == "get_media") requireNotNull(id)
            val offset = args["offset"]?.let {
                require(name == "get_media")
                requireNotNull((it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull)
                    .also { value -> require(value >= 0) }
            }
            val variant = args["representation"]?.let {
                require(name == "get_media" && offset == null)
                requireNotNull((it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content)
                    .also { value -> require(value == "ogg") }
            }
            val frameMs = args["frame_ms"]?.let {
                require(name == "get_media" && offset == null && variant == null)
                requireNotNull((it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull)
                    .also { value -> require(value in 0..86_400_000L) }
            }
            return runCatching {
                catalogue.content(id, maxMediaBytes, offset, ogg = variant == "ogg", frameMs = frameMs).also {
                    if (viewPhoto) check(it["type"] == JsonPrimitive("image"))
                }
            }.fold(
                onSuccess = { buildJsonObject { putJsonArray("content") { add(it) } } },
                onFailure = { failure -> buildJsonObject {
                    put("isError", true)
                    val code = when (failure.message) {
                        "catalogue_empty" -> "catalogue_empty"
                        "media_not_authorized" -> "media_not_authorized"
                        "media_too_large" -> "media_too_large"
                        "media_format_unavailable" -> "media_format_unavailable"
                        else -> "media_unavailable"
                    }
                    putJsonObject("_meta") { put("cyanbridge/error", code) }
                    putJsonArray("content") { add(text(when (code) {
                        "catalogue_empty" -> "O catálogo local está vazio."
                        "media_not_authorized" -> "Nenhuma fotografia ou ficheiro correspondente foi autorizado."
                        "media_format_unavailable" -> "Não existe uma versão Ogg para esta gravação."
                        "media_too_large" -> "Ficheiro acima do limite desta ligação. Para áudio ou vídeo, clientes com suporte podem pedir blocos com offset."
                        else -> "O ficheiro autorizado está indisponível ou excede o limite de transferência."
                    })) }
                } },
            )
        }
        val snapshot = catalogue.snapshot
        val data = when (name) {
            "get_status" -> buildJsonObject {
                put("connected", snapshot.connected)
                put("reported_at_ms", System.currentTimeMillis())
            }
            "get_battery" -> buildJsonObject {
                put("battery_percent", snapshot.battery?.let(::JsonPrimitive) ?: JsonNull)
                put("reported_at_ms", System.currentTimeMillis())
            }
            "get_sync_status" -> buildJsonObject {
                put("automatic", snapshot.automatic)
                put("syncing", snapshot.syncing)
                put("local_count", snapshot.localCount)
                put("reported_at_ms", System.currentTimeMillis())
            }
            "list_media" -> {
                val limit = (args["limit"] ?: JsonPrimitive(20)).jsonPrimitive.int
                require(limit in 1..50)
                val kind = args["kind"]?.jsonPrimitive?.contentOrNull
                require(kind == null || kind in setOf("image", "video", "audio"))
                catalogue.list(limit, kind, args["before"]?.jsonPrimitive?.contentOrNull, maxMediaBytes)
            }
            else -> throw IllegalArgumentException()
        }
        return buildJsonObject {
            put("structuredContent", data)
            putJsonArray("content") { add(text(data.toString())) }
        }
    }

    private fun widgetResource(html: String? = null) = buildJsonObject {
        put("uri", WIDGET_URI)
        put("mimeType", "text/html;profile=mcp-app")
        if (html == null) put("name", "Fotografia CyanBridge") else put("text", html)
        putJsonObject("_meta") {
            putJsonObject("ui") { putJsonObject("csp") {
                putJsonArray("connectDomains") {}
                putJsonArray("resourceDomains") {}
            } }
        }
    }

    private fun text(value: String) = buildJsonObject { put("type", "text"); put("text", value) }

    private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }

    companion object {
        private const val WIDGET_URI = "ui://cyanbridge/photo-v2.html"
        private val supported = setOf("2025-11-25", "2025-06-18", "2025-03-26")

        private fun schema(name: String, description: String, properties: JsonObject = buildJsonObject {},
                           required: String? = null, mutation: Boolean = false) = buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                put("properties", properties)
                if (required != null || mutation) putJsonArray("required") {
                    required?.let { add(JsonPrimitive(it)) }
                    if (mutation) add(JsonPrimitive("confirmed"))
                }
                if (mutation) put("additionalProperties", false)
            }
            putJsonObject("annotations") {
                put("readOnlyHint", !mutation)
                if (mutation) put("idempotentHint", true)
                put("destructiveHint", false)
                put("openWorldHint", false)
            }
        }

        private val widgetTool = JsonObject(
            schema("show_photo", "Show an authorised original photo in a compatible text client; defaults to the latest",
                buildJsonObject { putJsonObject("media_id") { put("type", "string") } }) +
                ("_meta" to buildJsonObject { putJsonObject("ui") { put("resourceUri", WIDGET_URI) } }),
        )

        private val captureSchemas = CaptureCommand.entries.map { command ->
            val action = when (command) {
                CaptureCommand.PHOTO -> "Take one photo"
                CaptureCommand.START_VIDEO -> "Start recording video"
                CaptureCommand.STOP_VIDEO -> "Stop the active video recording and import the file"
                CaptureCommand.START_AUDIO -> "Start recording audio on the glasses"
                CaptureCommand.STOP_AUDIO -> "Stop the active audio recording and import the file"
            }
            schema(command.tool, "$action only after a direct, explicit user request. " +
                "Use one unique request_id per user request and reuse it for transport retries. " +
                "Poll get_recording_status for BLE confirmation and the new local media ID.",
                buildJsonObject {
                    putJsonObject("request_id") { put("type", "string"); put("pattern", "^[A-Za-z0-9_-]{8,80}$") }
                    putJsonObject("confirmed") { put("type", "boolean"); put("const", true) }
                }, "request_id", mutation = true)
        } + schema("get_recording_status", "Get recording or capture state, BLE confirmation, duration, and new local media ID")

        private val schemas = listOf(
            schema("get_status", "Get the current glasses connection status"),
            schema("get_battery", "Get the latest known glasses battery percentage"),
            schema("list_media", "List items authorised in this session", buildJsonObject {
                putJsonObject("limit") { put("type", "integer"); put("minimum", 1); put("maximum", 50); put("default", 20) }
                putJsonObject("kind") {
                    put("type", "string")
                    putJsonArray("enum") { listOf("image", "video", "audio").forEach { add(JsonPrimitive(it)) } }
                }
                putJsonObject("before") { put("type", "string") }
            }),
            schema("get_latest_photo", "Return the bytes of the latest authorised photo"),
            schema("get_media", "Return authorised bytes by ID. Use offset for a byte range, representation=ogg for normalized audio, or frame_ms for a video keyframe as a JPEG.", buildJsonObject {
                putJsonObject("media_id") { put("type", "string") }
                putJsonObject("offset") { put("type", "integer"); put("minimum", 0) }
                putJsonObject("representation") { put("type", "string"); putJsonArray("enum") { add(JsonPrimitive("ogg")) } }
                putJsonObject("frame_ms") { put("type", "integer"); put("minimum", 0); put("maximum", 86_400_000) }
            }, "media_id"),
            schema("get_sync_status", "Get current import state and local catalogue count"),
        )
    }
}
