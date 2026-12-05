package org.bocw.platform.identity

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.bocw.platform.common.CurrentActor
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/v1/auth")
@Tag(name = "Auth: session", description = "Token refresh (rotating, single use), logout and caller introspection.")
class AuthController(private val tokens: TokenService) {

    @PostMapping("/refresh")
    @Operation(
        summary = "Exchange a refresh token for a new token pair",
        description = "The presented refresh token is consumed. Presenting an already-used token revokes the whole session (theft detection). " +
            "Role, regions and permissions are re-read from the database, so revoked devices and disabled users cannot refresh.",
    )
    fun refresh(@Valid @RequestBody body: RefreshBody): AuthTokens = tokens.refresh(body.refreshToken)

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Revoke the session the refresh token belongs to")
    fun logout(@Valid @RequestBody body: RefreshBody) {
        CurrentActor.require()
        tokens.logout(body.refreshToken)
    }

    @GetMapping("/me")
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Claims of the current access token")
    fun me(): MeResponse = CurrentActor.require().let {
        MeResponse(it.subject.toString(), it.role.wire, it.regionIds.map(Any::toString), it.perms.sorted(), it.deviceId?.toString())
    }
}
