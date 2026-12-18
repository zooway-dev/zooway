package org.zooway.control.checkin

import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.site.SiteUpdate
import org.zooway.control.dashboard.billing.DashboardRates
import org.zooway.control.dashboard.billing.dashboardWindow
import java.math.BigDecimal
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class OpsWalletTest {
    @Test fun `calendar months and currency quotes preserve exact decimals`() {
        val now = LocalDate.of(2024,2,29)
        val window = dashboardWindow(null,null,now)
        assertEquals(now.withDayOfMonth(1),window.from.atZone(DeploymentTime.zone).toLocalDate())
        assertEquals(now.plusDays(1),window.to.atZone(DeploymentTime.zone).toLocalDate())
        assertThrows(ResponseStatusException::class.java) { dashboardWindow("2024-01-01","2024-05-01",now) }
        assertThrows(ResponseStatusException::class.java) { dashboardWindow(null,"2024-03-01",now) }
        val rates = DashboardRates("CNY=0.14001")
        assertEquals(BigDecimal("0.420044001"),rates.usd("CNY",BigDecimal("3.0001")))
        assertEquals(BigDecimal.ONE,rates.usd("USD",BigDecimal.ONE))
        assertThrows(ResponseStatusException::class.java) { rates.usd("JPY",BigDecimal.ZERO) }
    }

    @Test fun `fixed and random check-in credits use whole minor units inside the configured interval`() {
        val yen = CheckinPolicy(true,"JPY",BigDecimal.ONE,BigDecimal.ONE)
        assertEquals(BigDecimal.ONE,yen.draw())
        assertThrows(ResponseStatusException::class.java) { yen.updated(CheckinUpdate(minAmount=BigDecimal("0.01"))) }
        val dinar = yen.updated(CheckinUpdate(currency="BHD",minAmount=BigDecimal("0.001"),maxAmount=BigDecimal("0.001")))
        assertEquals(BigDecimal("0.001"),dinar.draw())
        val interval = yen.updated(CheckinUpdate(currency="CNY",minAmount=BigDecimal("0.01"),maxAmount=BigDecimal("0.04")))
        repeat(64) {
            val credit = interval.draw()
            assertEquals(2,credit.scale())
            assertTrue(credit >= interval.min && credit <= interval.max)
        }
    }

    @Test fun `branding URLs accept local paths and reject active or disguised authorities`() {
        for (url in listOf("/assets/logo.svg","https://example.com/legal","","http://example.com/favicon.ico")) SiteUpdate(logoUrl=url).validate()
        for (url in listOf("//example.com","/\\example.com","/%2fexample.com","/foo%0d%0a","javascript:alert(1)","data:text/html,hi"))
            assertThrows(ResponseStatusException::class.java) { SiteUpdate(logoUrl=url).validate() }
        assertThrows(ResponseStatusException::class.java) { SiteUpdate(siteName=" ").validate() }
    }
}
