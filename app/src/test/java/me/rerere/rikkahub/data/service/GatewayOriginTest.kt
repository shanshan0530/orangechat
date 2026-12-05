package me.rerere.rikkahub.data.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayOriginTest {
    @Test fun gatewayProviderMayIncludePathOrDefaultPort() {
        assertTrue(sameGatewayOrigin("https://FIXTURE.invalid:443/v1", "https://fixture.invalid"))
        assertTrue(sameGatewayOrigin("https://fixture.invalid:8443/v1", "https://fixture.invalid:8443"))
    }

    @Test fun alternatePortSchemeOrHostKeepsMobileWriter() {
        val grant = "https://fixture.invalid"
        assertFalse(sameGatewayOrigin("https://fixture.invalid:8443/v1", grant))
        assertFalse(sameGatewayOrigin("http://fixture.invalid/v1", grant))
        assertFalse(sameGatewayOrigin("https://other.invalid/v1", grant))
    }
}
