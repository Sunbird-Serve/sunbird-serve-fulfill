package com.sunbird.serve.fulfill.VolunteeringService.services;

import com.sunbird.serve.fulfill.VolunteeringService.repositories.NominationRepository;
import com.sunbird.serve.fulfill.models.Nomination.Nomination;
import com.sunbird.serve.fulfill.models.enums.FulfillmentStatus;
import com.sunbird.serve.fulfill.models.enums.NominationStatus;
import com.sunbird.serve.fulfill.models.request.FulfillmentRequest;
import com.sunbird.serve.fulfill.models.request.NeedPlanRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for the "confirm or reject a nomination" step, i.e.
 * {@link NominationService#updateNomination}. A coordinator calls this after a volunteer
 * has nominated themselves for a need.
 *
 * <p>The database (NominationRepository) and FulfillmentService are Mockito mocks. The
 * serve-need and serve-volunteering services are replaced by {@link FakeDownstream}, which
 * records each HTTP call NominationService makes and replies with canned JSON. Nothing
 * needs to be running to run these tests.
 */
@ExtendWith(MockitoExtension.class)
class NominationServiceConfirmationTest {

    private static final String NEED_SERVICE = "http://need.test";
    private static final String VOLUNTEERING_SERVICE = "http://volunteering.test";

    private static final String NEED_ID = "need-1";
    private static final String VOLUNTEER_ID = "volunteer-1";
    private static final String COORDINATOR_ID = "coordinator-1";
    private static final String REQUIREMENT_ID = "requirement-1";
    private static final String OCCURRENCE_ID = "occurrence-1";
    private static final UUID NEED_PLAN_ID = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
    private static final Map<String, String> CALLER_HEADERS = Map.of("authorization", "Bearer coordinator-token");

    @Mock
    private NominationRepository nominationRepository;

    @Mock
    private FulfillmentService fulfillmentService;

    private FakeDownstream downstream;
    private NominationService nominationService;

    @BeforeEach
    void setUp() {
        downstream = new FakeDownstream();
        nominationService = new NominationService(
                nominationRepository,
                WebClient.builder().exchangeFunction(downstream),
                new NeedPlanRequest(),
                new FulfillmentRequest(),
                fulfillmentService,
                new RestTemplate(),
                "http://serve.test",
                NEED_SERVICE,
                VOLUNTEERING_SERVICE);
    }

    // ---------------------------------------------------------------------------------
    // Approving a nomination
    // ---------------------------------------------------------------------------------

    @Test
    @DisplayName("Approving marks the nomination Approved and saves it")
    void approve_savesNominationAsApproved() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        Nomination result = nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Approved, null, CALLER_HEADERS);

        assertEquals(NominationStatus.Approved, result.getNominationStatus());
        verify(nominationRepository).save(nomination);
    }

    @Test
    @DisplayName("Approving activates the volunteer in serve-volunteering")
    void approve_activatesVolunteer() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Approved, null, CALLER_HEADERS);

        Call call = downstream.single(HttpMethod.PUT,
                VOLUNTEERING_SERVICE + "/api/v1/serve-volunteering/user/status/update/" + VOLUNTEER_ID);
        assertTrue(call.body().contains("\"status\":\"Active\""), call.body());
        assertTrue(call.body().contains("\"send\":true"), call.body());
    }

    @Test
    @DisplayName("Approving marks the need Assigned in serve-need")
    void approve_marksNeedAssigned() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Approved, null, CALLER_HEADERS);

        assertEquals("Assigned", downstream.needStatusSentFor(NEED_ID));
    }

    @Test
    @DisplayName("Approving creates a need plan and an in-progress fulfillment for the volunteer")
    void approve_createsNeedPlanAndFulfillment() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Approved, null, CALLER_HEADERS);

        Call needPlan = downstream.single(HttpMethod.POST, NEED_SERVICE + "/api/v1/serve-need/need-plan/create");
        assertTrue(needPlan.body().contains("\"needId\":\"" + NEED_ID + "\""), needPlan.body());
        assertTrue(needPlan.body().contains("\"occurrenceId\":\"" + OCCURRENCE_ID + "\""), needPlan.body());

        ArgumentCaptor<FulfillmentRequest> fulfillment = ArgumentCaptor.forClass(FulfillmentRequest.class);
        verify(fulfillmentService).createFulfillment(fulfillment.capture());
        assertEquals(NEED_ID, fulfillment.getValue().getNeedId());
        assertEquals(NEED_PLAN_ID.toString(), fulfillment.getValue().getNeedPlanId());
        assertEquals(VOLUNTEER_ID, fulfillment.getValue().getAssignedUserId());
        assertEquals(COORDINATOR_ID, fulfillment.getValue().getCoordUserId());
        assertEquals(FulfillmentStatus.InProgress, fulfillment.getValue().getFulfillmentStatus());
    }

    @Test
    @DisplayName("Every downstream call carries the caller's Authorization header")
    void approve_forwardsCallerToken() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Approved, null, CALLER_HEADERS);

        assertFalse(downstream.calls.isEmpty());
        for (Call call : downstream.calls) {
            assertEquals("Bearer coordinator-token", call.authorization(), call.method() + " " + call.url());
        }
    }

    // ---------------------------------------------------------------------------------
    // Rejecting a nomination
    // ---------------------------------------------------------------------------------

    @Test
    @DisplayName("Rejecting records the coordinator's reason and does not assign the volunteer")
    void reject_recordsReasonAndDoesNotAssign() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        Nomination result = nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Rejected, "Timing does not suit the school", CALLER_HEADERS);

        assertEquals(NominationStatus.Rejected, result.getNominationStatus());
        assertEquals("Timing does not suit the school", result.getComments());
        assertTrue(downstream.find(HttpMethod.PUT, VOLUNTEERING_SERVICE + "/api/v1/serve-volunteering/user/status/update/" + VOLUNTEER_ID).isEmpty(),
                "a rejected volunteer must not be activated");
        assertTrue(downstream.find(HttpMethod.POST, NEED_SERVICE + "/api/v1/serve-need/need-plan/create").isEmpty(),
                "no need plan for a rejected volunteer");
        verify(fulfillmentService, never()).createFulfillment(any());
    }

    @Test
    @DisplayName("Rejecting with a blank reason keeps any earlier comments")
    void reject_blankReasonKeepsEarlierComments() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        nomination.setComments("Earlier note");
        givenNominationsForNeed(nomination);

        Nomination result = nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Rejected, "   ", CALLER_HEADERS);

        assertEquals("Earlier note", result.getComments());
    }

    @Test
    @DisplayName("Rejecting one volunteer keeps the need Assigned if another volunteer is already approved")
    void reject_needStaysAssignedWhenAnotherIsApproved() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination, nomination(NominationStatus.Approved));

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Rejected, null, CALLER_HEADERS);

        assertEquals("Assigned", downstream.needStatusSentFor(NEED_ID));
    }

    @Test
    @DisplayName("Rejecting one volunteer leaves the need Nominated while others are still waiting for review")
    void reject_needStaysNominatedWhileOthersArePending() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination, nomination(NominationStatus.Nominated));

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Rejected, null, CALLER_HEADERS);

        assertEquals("Nominated", downstream.needStatusSentFor(NEED_ID));
    }

    @Test
    @DisplayName("Rejecting the only nomination puts the need back to Approved so volunteers can nominate again")
    void reject_onlyNominationReopensNeed() {
        Nomination nomination = nomination(NominationStatus.Nominated);
        givenNominationsForNeed(nomination);

        nominationService.updateNomination(
                VOLUNTEER_ID, nomination.getId().toString(), NominationStatus.Rejected, null, CALLER_HEADERS);

        assertEquals("Approved", downstream.needStatusSentFor(NEED_ID));
    }

    // ---------------------------------------------------------------------------------
    // Test data helpers
    // ---------------------------------------------------------------------------------

    private static Nomination nomination(NominationStatus status) {
        return Nomination.builder()
                .id(UUID.randomUUID())
                .needId(NEED_ID)
                .nominatedUserId(VOLUNTEER_ID)
                .nominationStatus(status)
                .build();
    }

    /**
     * The first nomination is the one being confirmed or rejected. The repository returns
     * that same object from findAllByNeedId, as JPA does within one request, so the status
     * change is visible when the service checks the other nominations for the need.
     */
    private void givenNominationsForNeed(Nomination target, Nomination... others) {
        List<Nomination> all = new ArrayList<>();
        all.add(target);
        all.addAll(List.of(others));
        when(nominationRepository.findById(target.getId())).thenReturn(Optional.of(target));
        when(nominationRepository.findAllByNeedId(NEED_ID)).thenReturn(all);
        when(nominationRepository.save(any(Nomination.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    // ---------------------------------------------------------------------------------
    // Fake serve-need / serve-volunteering
    // ---------------------------------------------------------------------------------

    record Call(HttpMethod method, String url, String authorization, String body) {
    }

    /** Stands in for the network: records every request and answers with canned JSON. */
    static class FakeDownstream implements ExchangeFunction {

        final List<Call> calls = new ArrayList<>();

        @Override
        public Mono<ClientResponse> exchange(ClientRequest request) {
            String url = request.url().toString();
            calls.add(new Call(request.method(), url, request.headers().getFirst(HttpHeaders.AUTHORIZATION), bodyOf(request)));

            String json = null;
            if (request.method() == HttpMethod.GET && url.equals(NEED_SERVICE + "/api/v1/serve-need/need/" + NEED_ID)) {
                json = "{\"name\":\"Class 6 Maths\",\"userId\":\"" + COORDINATOR_ID + "\",\"requirementId\":\"" + REQUIREMENT_ID + "\"}";
            } else if (request.method() == HttpMethod.GET && url.equals(NEED_SERVICE + "/api/v1/serve-need/need-requirement/" + REQUIREMENT_ID)) {
                json = "{\"occurrenceId\":\"" + OCCURRENCE_ID + "\"}";
            } else if (request.method() == HttpMethod.POST && url.equals(NEED_SERVICE + "/api/v1/serve-need/need-plan/create")) {
                json = "{\"id\":\"" + NEED_PLAN_ID + "\",\"needId\":\"" + NEED_ID + "\"}";
            }

            ClientResponse.Builder response = ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            return Mono.just(json == null ? response.build() : response.body(json).build());
        }

        List<Call> find(HttpMethod method, String url) {
            return calls.stream().filter(c -> c.method() == method && c.url().equals(url)).toList();
        }

        Call single(HttpMethod method, String url) {
            List<Call> matches = find(method, url);
            assertEquals(1, matches.size(), "expected exactly one " + method + " " + url + " but calls were " + calls);
            return matches.get(0);
        }

        /** The value of ?status= on the PUT that updates the need's status. */
        String needStatusSentFor(String needId) {
            String prefix = NEED_SERVICE + "/api/v1/serve-need/need/status/" + needId + "?status=";
            List<Call> updates = calls.stream()
                    .filter(c -> c.method() == HttpMethod.PUT && c.url().startsWith(prefix))
                    .toList();
            assertEquals(1, updates.size(), "expected exactly one need status update but calls were " + calls);
            return updates.get(0).url().substring(prefix.length());
        }

        private static String bodyOf(ClientRequest request) {
            MockClientHttpRequest captured = new MockClientHttpRequest(request.method(), request.url());
            request.body().insert(captured, new BodyInserter.Context() {
                @Override
                public List<HttpMessageWriter<?>> messageWriters() {
                    return ExchangeStrategies.withDefaults().messageWriters();
                }

                @Override
                public Optional<org.springframework.http.server.reactive.ServerHttpRequest> serverRequest() {
                    return Optional.empty();
                }

                @Override
                public Map<String, Object> hints() {
                    return Map.of();
                }
            }).block();
            return captured.getBodyAsString().defaultIfEmpty("").block();
        }
    }
}
