package dev.notypie.gateway.configurations

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.cloud.gateway.config.GatewayProperties
import org.springframework.cloud.gateway.config.GlobalCorsProperties
import org.springframework.cloud.gateway.route.RouteDefinition
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.springframework.http.server.PathContainer
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource
import org.springframework.web.util.pattern.PathPatternParser

class ProdGatewayConfigSpec :
    BehaviorSpec({
        val environment =
            StandardEnvironment().apply {
                propertySources.addFirst(
                    MapPropertySource(
                        "configmap",
                        mapOf(
                            "PRJ_BE_URI" to "http://blog",
                            "PRJ_DOK_URI" to "http://dok",
                            "PRJ_FILE_URI" to "http://file",
                            "PRJ_DOK_ORIGINS" to "https://app.example",
                        ),
                    ),
                )
                YamlPropertySourceLoader()
                    .load("prod", ClassPathResource("application-prod.yaml"))
                    .forEach(propertySources::addLast)
            }
        val binder = Binder.get(environment)

        given("the prod route table") {
            val routes = binder.bind(GatewayProperties.PREFIX, GatewayProperties::class.java).get().routes

            fun RouteDefinition.matches(path: String) =
                predicates
                    .filter { it.name == "Path" }
                    .flatMap { it.args.values }
                    .any { PathPatternParser.defaultInstance.parse(it).matches(PathContainer.parsePath(path)) }

            fun routeIds(path: String) = routes.filter { it.matches(path) }.map { it.id }

            `when`("a path under /integrations or an existing blog path is looked up") {
                then("no other route competes for /integrations, and it takes nothing from /v1") {
                    routeIds("/integrations/mcp") shouldBe listOf("BLOG-INTEGRATIONS")
                    routeIds("/integrations/drafts") shouldBe listOf("BLOG-INTEGRATIONS")
                    routeIds("/v1/posts/1") shouldBe listOf("BLOG-CACHED", "BLOG-DEFAULT")
                }
            }

            `when`("BLOG-INTEGRATIONS is compared with BLOG-DEFAULT") {
                val integrations = routes.single { it.id == "BLOG-INTEGRATIONS" }
                val default = routes.single { it.id == "BLOG-DEFAULT" }
                then("it has the same backend and filters: size limit and breaker, no response cache") {
                    integrations.uri shouldBe default.uri
                    integrations.filters shouldBe default.filters
                    integrations.filters.map { it.name } shouldBe listOf("RequestSize", "CircuitBreaker")
                }
            }
        }

        given("the prod CORS configuration") {
            val globalCors =
                binder
                    .bind("${GatewayProperties.PREFIX}.globalcors", GlobalCorsProperties::class.java)
                    .get()
            val source =
                UrlBasedCorsConfigurationSource().apply { setCorsConfigurations(globalCors.corsConfigurations) }

            fun corsFor(path: String): CorsConfiguration =
                source
                    .getCorsConfiguration(MockServerWebExchange.from(MockServerHttpRequest.post(path)))
                    .shouldNotBeNull()

            `when`("/integrations and another path are resolved") {
                val integrations = corsFor("/integrations/mcp")
                val other = corsFor("/v1/posts")
                then("the connector origins are allowed on /integrations only, without credentials") {
                    integrations.allowedOrigins shouldBe listOf("https://claude.ai", "https://claude.com")
                    integrations.allowedOriginPatterns shouldBe null
                    integrations.allowCredentials shouldBe false
                    integrations.allowedMethods shouldBe listOf("POST")
                    other.allowedOrigins shouldBe null
                    other.allowedOriginPatterns shouldBe listOf("https://app.example")
                    other.allowCredentials shouldBe true
                }
            }
        }
    })
