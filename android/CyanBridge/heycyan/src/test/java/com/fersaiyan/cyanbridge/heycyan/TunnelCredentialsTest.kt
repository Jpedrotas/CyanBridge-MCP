package com.fersaiyan.cyanbridge.heycyan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelCredentialsTest {
    private val id = "tunnel_0123456789abcdef0123456789abcdef"

    @Test
    fun acceptsRuntimeFormatAndRejectsAdministrativeKeysAndUnsafeIds() {
        assertTrue(TunnelCredentials(id, "sk-runtime-test-only").valid())
        assertTrue(TunnelCredentials(id.replace("tunnel_", "tunnel_ab12_"), "sk-runtime-test-only").valid())
        assertFalse(TunnelCredentials(id, "sk-admin-test-only").valid())
        assertFalse(TunnelCredentials(id, "sk-runtime-test\nonly").valid())
        assertFalse(TunnelCredentials("tunnel_../photo", "sk-runtime-test-only").valid())
    }
}
