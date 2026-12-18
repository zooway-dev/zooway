package org.zooway.control.config.bootstrap

import org.zooway.control.accounts.keys.KeyGuardrails
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.management.AccountAdministrationService.NewTeam
import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.SupplierStatement
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.billing.wallet.WalletTerms
import org.zooway.control.http.ControlProblem
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.publishing.IssueCodes
import java.math.BigDecimal
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverters
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.module.SimpleModule

/** Only these public write DTOs use the financial wire format. Stored statements use the application's usual mapper. */
@Configuration(proxyBeanMethods = false)
internal class FinancialRequestJson : WebMvcConfigurer {
    override fun configureMessageConverters(builder: HttpMessageConverters.ServerBuilder) {
        builder.configureMessageConverters { converter ->
            if (converter is JacksonJsonHttpMessageConverter) registerFinancialInputs(converter)
        }
    }

    private fun registerFinancialInputs(converter: JacksonJsonHttpMessageConverter) {
        val module = SimpleModule().addDeserializer(BigDecimal::class.java, FinancialDecimalReader)
        val json = converter.mapper.rebuild().addModule(module).build()
        val inputs = listOf(CardVersion::class, EndpointVersion::class, GroupVersion::class, WalletFunding::class,
            WalletTerms::class, Adjustment::class, SupplierStatement::class, IssueCodes::class, NewTeam::class,
            KeyRequest::class, KeyGuardrails::class)
        for (input in inputs) {
            converter.registerMappersForType(input.java) { mappings ->
                mappings[MediaType.APPLICATION_JSON] = json
                mappings[MediaType("application", "*+json")] = json
            }
        }
    }
}

private object FinancialDecimalReader : ValueDeserializer<BigDecimal>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): BigDecimal {
        // Supplier statements share a map for video seconds and counts of images or audio tokens.
        val location = parser.streamReadContext()
        if (location.parent?.currentName() == "nativeUsage" && parser.currentName() != "videoSeconds" &&
            parser.currentToken().isNumeric) return parser.decimalValue
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            val text = parser.string
            if (text.length <= parser.streamReadConstraints().maxNumberLength &&
                text.all { it in '0'..'9' || it == '.' || it == '-' }) {
                text.toBigDecimalOrNull()?.let { return it }
            }
        }
        throw ControlProblem(HttpStatus.BAD_REQUEST, "DECIMAL_STRING_REQUIRED", location.pathAsPointer().toString(),
            "Send this decimal as a quoted plain decimal, for example \"0.20\".")
    }
}
