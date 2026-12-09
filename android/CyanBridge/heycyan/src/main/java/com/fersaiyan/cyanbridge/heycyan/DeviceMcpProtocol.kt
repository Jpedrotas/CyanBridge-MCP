package com.fersaiyan.cyanbridge.heycyan

import kotlinx.serialization.json.*

internal class DeviceMcpProtocol(
    private val catalogue: DeviceMcpCatalogue,
    private val maxMediaBytes: Int = Int.MAX_VALUE,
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
                "tools/list" -> buildJsonObject { putJsonArray("tools") { schemas.forEach(::add) } }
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
        putJsonObject("capabilities") { putJsonObject("tools") {} }
        putJsonObject("serverInfo") { put("name", "CyanBridge-MCP"); put("version", "0.1.0") }
    }

    private fun invoke(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException()
        val args = params["arguments"]?.jsonObject.orEmpty()
        if (name == "get_media" || name == "get_latest_photo") {
            val id = if (name == "get_media") args["media_id"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { Regex("[0-9a-f]{64}").matches(it) } ?: throw IllegalArgumentException() else null
            return runCatching { catalogue.content(id, maxMediaBytes) }.fold(
                onSuccess = { buildJsonObject { putJsonArray("content") { add(it) } } },
                onFailure = { buildJsonObject {
                    put("isError", true)
                    putJsonArray("content") { add(text("No matching item in the shared catalogue")) }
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
                catalogue.list(limit, kind, args["before"]?.jsonPrimitive?.contentOrNull)
            }
            else -> throw IllegalArgumentException()
        }
        return buildJsonObject {
            put("structuredContent", data)
            putJsonArray("content") { add(text(data.toString())) }
        }
    }

    private fun text(value: String) = buildJsonObject { put("type", "text"); put("text", value) }

    private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") { put("code", code); put("message", message) }
    }

    companion object {
        private val supported = setOf("2025-11-25", "2025-06-18", "2025-03-26")

        private fun schema(name: String, description: String, properties: JsonObject = buildJsonObject {},
                           required: String? = null) = buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                put("properties", properties)
                if (required != null) putJsonArray("required") { add(JsonPrimitive(required)) }
            }
            putJsonObject("annotations") {
                put("readOnlyHint", true)
                put("destructiveHint", false)
                put("openWorldHint", false)
            }
        }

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
            schema("get_media", "Return the authorised item's bytes by opaque ID", buildJsonObject {
                putJsonObject("media_id") { put("type", "string") }
            }, "media_id"),
            schema("get_sync_status", "Get current import state and local catalogue count"),
        )
    }
}
