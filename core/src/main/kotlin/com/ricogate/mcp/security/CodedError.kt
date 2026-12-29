package com.ricogate.mcp.security

class CodedError(
    val code: String,
    override val message: String,
    val details: Map<String, String> = emptyMap(),
    cause: Throwable? = null
) : RuntimeException(message, cause)
