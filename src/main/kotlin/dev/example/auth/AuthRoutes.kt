package dev.example.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.mongodb.MongoWriteException
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Filters.eq
import com.mongodb.client.model.Updates.set
import com.mongodb.kotlin.client.coroutine.MongoCollection
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.bson.Document
import org.bson.types.ObjectId
import org.slf4j.LoggerFactory
import java.util.Date

private const val JWT_ISSUER = "daily-wins-api"
private const val JWT_AUDIENCE = "daily-wins-client"
private const val ACCESS_TOKEN_LIFETIME_SECONDS = 24 * 60 * 60L
private val emailPattern = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
private val logger = LoggerFactory.getLogger("dev.example.auth.AuthRoutes")

@Serializable
private data class RegisterRequest(
    val email: String,
    val password: String,
    val displayName: String,
)

@Serializable
private data class LoginRequest(
    val email: String,
    val password: String,
)

@Serializable
private data class AuthResponse(
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresInSeconds: Long = ACCESS_TOKEN_LIFETIME_SECONDS,
    val userId: String,
    val email: String,
)

@Serializable
private data class AuthError(val error: String)

fun Route.authRoutes(
    users: MongoCollection<Document>,
    tasks: MongoCollection<Document>,
    jwtSecret: String,
) {
    route("/auth") {
        post("/register") {
            try {
                val request = try {
                    call.receive<RegisterRequest>()
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.BadRequest, AuthError("Send valid JSON account details."))
                    return@post
                }

                val email = request.email.trim().lowercase()
                val displayName = request.displayName.trim()
                if (email.length > 254 || !emailPattern.matches(email)) {
                    call.respond(HttpStatusCode.BadRequest, AuthError("Please provide a valid email address."))
                    return@post
                }
                if (request.password.length < 12) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        AuthError("Password must be at least 12 characters long."),
                    )
                    return@post
                }
                if (displayName.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, AuthError("Name cannot be empty."))
                    return@post
                }
                if (request.password.length > 256 || displayName.length > 80) {
                    call.respond(HttpStatusCode.BadRequest, AuthError("The provided account details are too long."))
                    return@post
                }

                users.createIndex(Indexes.ascending("email"), IndexOptions().unique(true))

                val existingUser = users.find(eq("email", email)).firstOrNull()
                if (existingUser != null) {
                    call.respond(
                        HttpStatusCode.Conflict,
                        AuthError("This account already exists, kindly sign in!"),
                    )
                    return@post
                }

                val passwordHash = withContext(Dispatchers.Default) {
                    PasswordHasher.hashPassword(request.password)
                }
                val userId = ObjectId()
                val now = Date()
                val user = Document("_id", userId)
                    .append("email", email)
                    .append("passwordHash", passwordHash)
                    .append("displayName", displayName)
                    .append("vision", "")
                    .append("mission", "")
                    .append("encouragementStyle", "CHEERFUL")
                    .append("timeZone", "Africa/Nairobi")
                    .append("createdAt", now)

                try {
                    users.insertOne(user)
                } catch (exception: MongoWriteException) {
                    if (exception.error.code == 11000) {
                        call.respond(
                            HttpStatusCode.Conflict,
                            AuthError("This account already exists, kindly sign in!"),
                        )
                        return@post
                    }
                    throw exception
                }

                // Give the first registered user ownership of tasks created before sign-in was added.
                tasks.updateMany(eq("userId", null), set("userId", userId.toHexString()))

                call.respond(
                    HttpStatusCode.Created,
                    AuthResponse(
                        accessToken = createAccessToken(userId, jwtSecret),
                        userId = userId.toHexString(),
                        email = email,
                    ),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.error("Registration failed", e)
                call.respond(
                    HttpStatusCode.InternalServerError,
                    AuthError("An unexpected server error occurred."),
                )
            }
        }

        post("/login") {
            try {
                val request = try {
                    call.receive<LoginRequest>()
                } catch (_: Exception) {
                    call.respond(HttpStatusCode.BadRequest, AuthError("Send valid JSON login details."))
                    return@post
                }

                val email = request.email.trim().lowercase()
                val user = users.find(eq("email", email)).firstOrNull()
                val storedHash = user?.getString("passwordHash")
                val passwordMatches = if (storedHash == null) {
                    false
                } else {
                    withContext(Dispatchers.Default) {
                        PasswordHasher.verifyPassword(request.password, storedHash)
                    }
                }

                if (user == null || !passwordMatches) {
                    call.respond(HttpStatusCode.Unauthorized, AuthError("Invalid email or password"))
                    return@post
                }

                val userId = user.getObjectId("_id")
                call.respond(
                    AuthResponse(
                        accessToken = createAccessToken(userId, jwtSecret),
                        userId = userId.toHexString(),
                        email = email,
                    ),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.error("Login failed", e)
                call.respond(
                    HttpStatusCode.InternalServerError,
                    AuthError("An unexpected server error occurred."),
                )
            }
        }
    }
}

private fun createAccessToken(userId: ObjectId, jwtSecret: String): String {
    val now = Date()
    val expiresAt = Date(now.time + ACCESS_TOKEN_LIFETIME_SECONDS * 1000)
    return JWT.create()
        .withIssuer(JWT_ISSUER)
        .withAudience(JWT_AUDIENCE)
        .withSubject(userId.toHexString())
        .withIssuedAt(now)
        .withExpiresAt(expiresAt)
        .sign(Algorithm.HMAC256(jwtSecret))
}

fun jwtIssuer(): String = JWT_ISSUER

fun jwtAudience(): String = JWT_AUDIENCE
