package com.example.auroratv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ServerProfilesTest {
    @Test fun validateServerUrl_normalizesTrailingSlash() {
        assertEquals("https://emby.example.com/base", ServerProfiles.validateServerUrl(" https://emby.example.com/base/ "))
    }

    @Test fun validateServerUrl_rejectsCredentialsAndQuery() {
        assertThrows(IllegalArgumentException::class.java) {
            ServerProfiles.validateServerUrl("https://user@emby.example.com")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerProfiles.validateServerUrl("https://emby.example.com/?redirect=http://other")
        }
    }

    @Test fun validateServerUrl_acceptsHttpForLanServer() {
        assertEquals("http://192.168.1.20:8096", ServerProfiles.validateServerUrl("http://192.168.1.20:8096"))
    }
}
