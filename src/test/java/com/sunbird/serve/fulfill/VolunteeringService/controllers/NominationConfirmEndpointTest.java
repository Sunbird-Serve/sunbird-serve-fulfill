package com.sunbird.serve.fulfill.VolunteeringService.controllers;

import com.sunbird.serve.fulfill.VolunteeringService.services.NominationService;
import com.sunbird.serve.fulfill.config.JwtTenantFilter;
import com.sunbird.serve.fulfill.config.KeycloakJwtAuthenticationConverter;
import com.sunbird.serve.fulfill.config.SecurityConfig;
import com.sunbird.serve.fulfill.config.SecurityErrorHandler;
import com.sunbird.serve.fulfill.models.Nomination.Nomination;
import com.sunbird.serve.fulfill.models.enums.NominationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests who may call the "confirm or reject a nomination" endpoint:
 * {@code POST /nomination/nominate/{nominatedUserId}/confirm/{nominationId}?status=...}
 *
 * <p>Uses the real SecurityConfig and Keycloak role mapping. Only JWT signature checking is
 * replaced: the mocked JwtDecoder turns a bearer token string into a token carrying the
 * roles the test asks for.
 */
@WebMvcTest(NominationController.class)
@Import({SecurityConfig.class, KeycloakJwtAuthenticationConverter.class, JwtTenantFilter.class, SecurityErrorHandler.class})
class NominationConfirmEndpointTest {

    private static final String CONFIRM_URL = "/nomination/nominate/{nominatedUserId}/confirm/{nominationId}";
    private static final String VOLUNTEER_ID = "volunteer-1";
    private static final String NEED_ID = "need-1";
    private static final UUID NOMINATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    private MockMvc mvc;

    @MockBean
    private NominationService nominationService;

    @MockBean
    private JwtDecoder jwtDecoder;

    @Test
    @DisplayName("Without a token the request is refused with 401")
    void withoutToken_returns401() throws Exception {
        mvc.perform(post(CONFIRM_URL, VOLUNTEER_ID, NOMINATION_ID).param("status", "Approved"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(nominationService);
    }

    @Test
    @DisplayName("A volunteer cannot confirm nominations (403)")
    void volunteer_returns403() throws Exception {
        mvc.perform(post(CONFIRM_URL, VOLUNTEER_ID, NOMINATION_ID)
                        .param("status", "Approved")
                        .header(HttpHeaders.AUTHORIZATION, bearerTokenWithRoles("Volunteer")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(nominationService);
    }

    @ParameterizedTest(name = "{0} can confirm a nomination")
    @ValueSource(strings = {"sAdmin", "nAdmin", "nCoordinator", "vAdmin", "vCoordinator"})
    void staffRole_confirmsAndNotifiesVolunteer(String role) throws Exception {
        when(nominationService.updateNomination(eq(VOLUNTEER_ID), eq(NOMINATION_ID.toString()),
                eq(NominationStatus.Approved), any(), anyMap()))
                .thenReturn(Nomination.builder()
                        .id(NOMINATION_ID)
                        .needId(NEED_ID)
                        .nominatedUserId(VOLUNTEER_ID)
                        .nominationStatus(NominationStatus.Approved)
                        .build());

        mvc.perform(post(CONFIRM_URL, VOLUNTEER_ID, NOMINATION_ID)
                        .param("status", "Approved")
                        .header(HttpHeaders.AUTHORIZATION, bearerTokenWithRoles(role)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nominationStatus").value("Approved"))
                .andExpect(jsonPath("$.needId").value(NEED_ID));

        verify(nominationService).sendEmailToVolunteerAsync(VOLUNTEER_ID, NominationStatus.Approved, NEED_ID);
    }

    /** A bearer header whose token the mocked decoder turns into a Keycloak-style JWT with the given roles. */
    private String bearerTokenWithRoles(String... roles) {
        String tokenValue = "token-for-" + String.join("-", roles);
        when(jwtDecoder.decode(tokenValue)).thenReturn(Jwt.withTokenValue(tokenValue)
                .header("alg", "RS256")
                .subject("caller-1")
                .claim("preferred_username", "caller")
                .claim("roles", List.of(roles))
                .build());
        return "Bearer " + tokenValue;
    }
}
