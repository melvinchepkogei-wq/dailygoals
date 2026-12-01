package dev.example

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.mongodb.kotlin.client.coroutine.MongoClient
import dev.example.auth.authRoutes
import dev.example.auth.jwtAudience
import dev.example.auth.jwtIssuer
import dev.example.profile.profileRoutes
import dev.example.tasks.streakRoute
import dev.example.tasks.taskRoutes
import io.github.cdimascio.dotenv.dotenv
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.bson.Document
import org.bson.types.ObjectId
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("dev.example.Application")

@Serializable
private data class ErrorResponse(val error: String)

fun main() {
    val dotenv = dotenv { ignoreIfMissing = true }
    fun setting(name: String): String? = System.getenv(name) ?: dotenv[name]

    val port = setting("PORT")?.toIntOrNull() ?: 10000
    val mongoUri = setting("MONGODB_URI")
        ?.takeIf(String::isNotBlank)
        ?: error("MONGODB_URI is missing. Add your MongoDB Atlas URI to .env.")
    val databaseName = setting("MONGODB_DATABASE") ?: "app_db"
    val jwtSecret = setting("JWT_SECRET")
        ?.takeIf { it.length >= 64 }
        ?: error("JWT_SECRET is missing or too short. Add a 32-byte random key to .env.")
    val mongoClient = MongoClient.create(mongoUri)
    val database = mongoClient.getDatabase(databaseName)
    val taskCollection = database.getCollection<Document>("tasks")
    val userCollection = database.getCollection<Document>("users")
    val jwtVerifier = JWT.require(Algorithm.HMAC256(jwtSecret))
        .withIssuer(jwtIssuer())
        .withAudience(jwtAudience())
        .build()

    embeddedServer(Netty, host = "0.0.0.0", port = port) {
        install(ContentNegotiation) {
            json()
        }

        install(StatusPages) {
            status(HttpStatusCode.NotFound) { call, status ->
                call.respond(status, ErrorResponse("The requested resource was not found."))
            }
            status(HttpStatusCode.MethodNotAllowed) { call, status ->
                call.respond(status, ErrorResponse("The request method is not allowed for this resource."))
            }
            exception<Throwable> { call, cause ->
                if (cause is CancellationException) throw cause
                logger.error("Unhandled server error", cause)
                call.respond(
                    HttpStatusCode.InternalServerError,
                    ErrorResponse("An unexpected server error occurred."),
                )
            }
        }

        install(Authentication) {
            jwt("auth-jwt") {
                realm = "daily-wins"
                verifier(jwtVerifier)
                validate { credential ->
                    val subject = credential.payload.subject
                    if (subject != null && ObjectId.isValid(subject)) {
                        JWTPrincipal(credential.payload)
                    } else {
                        null
                    }
                }
                challenge { _, _ ->
                    call.respondText(
                        text = "{\"error\":\"A valid bearer token is required.\"}",
                        contentType = ContentType.Application.Json,
                        status = HttpStatusCode.Unauthorized,
                    )
                }
            }
        }

        environment.monitor.subscribe(ApplicationStopped) {
            mongoClient.close()
        }

        routing {
            get("/health") {
                call.respondText(
                    text = "{\"status\":\"ok\"}",
                    contentType = ContentType.Application.Json,
                )
            }

            authRoutes(userCollection, taskCollection, jwtSecret)

            get("/health/db") {
                val (response, status) = try {
                    database.runCommand(Document("ping", 1))
                    "{\"status\":\"ok\",\"database\":\"connected\"}" to HttpStatusCode.OK
                } catch (exception: Exception) {
                    logger.error(
                        "MongoDB health check failed (${exception.javaClass.simpleName})",
                    )
                    "{\"status\":\"error\",\"database\":\"unavailable\"}" to
                        HttpStatusCode.ServiceUnavailable
                }

                call.respondText(
                    text = response,
                    contentType = ContentType.Application.Json,
                    status = status,
                )
            }

            authenticate("auth-jwt") {
                taskRoutes(taskCollection)
                streakRoute(taskCollection, userCollection)
                profileRoutes(userCollection)
            }
        }
    }.start(wait = true)
}
