package com.alliswell.flights;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class FlightOfferScheduleTest {
    private final ObjectMapper json = new ObjectMapper();
    private final FlightOfferCatalog catalog = new FlightOfferCatalog(
            Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC));

    @Test
    void preservesReliableUtcArrivalAcrossInternationalDateLine() throws Exception {
        ObjectNode itinerary = itinerary("ICN", "LAX", "2030-01-02T00:00:00", "2030-01-01T17:00:00");
        ObjectNode segment = (ObjectNode) itinerary.path("outbound").path("segments").get(0);
        segment.put("departure_time_utc", "2030-01-01T15:00:00Z");
        segment.put("arrival_time_utc", "2030-01-02T01:00:00");
        var offer = attach(itinerary);
        assertEquals(Instant.parse("2030-01-01T15:00:00Z"), offer.departureAt());
        assertEquals(Instant.parse("2030-01-02T01:00:00Z"), offer.arrivalAt());
        assertEquals(-1, offer.dayDiff());
    }

    @Test
    void usesMeasuredDurationWhenArrivalTimezoneIsUnavailableAndDoesNotGuessWithoutIt() throws Exception {
        ObjectNode measured = itinerary("ICN", "ZZZ", "2030-01-02T09:00:00", "2030-01-02T11:00:00");
        ((ObjectNode) measured.path("outbound")).put("duration_minutes", 120);
        var offer = attach(measured);
        assertEquals(Instant.parse("2030-01-02T02:00:00Z"), offer.arrivalAt());

        ObjectNode unknown = itinerary("ICN", "ZZZ", "2030-01-02T09:00:00", "2030-01-02T11:00:00");
        assertNull(attach(unknown).arrivalAt());
    }

    @Test
    void resolvesKnownAirportTimezoneForReturnButRejectsAmbiguousDepartureTime() throws Exception {
        var back = attach(itinerary("KIX", "ICN", "2030-01-02T09:00:00", "2030-01-02T11:00:00"));
        assertEquals(Instant.parse("2030-01-02T00:00:00Z"), back.departureAt());
        assertEquals(Instant.parse("2030-01-02T02:00:00Z"), back.arrivalAt());

        ObjectNode ambiguous = itinerary("JFK", "ICN", "2027-11-07T01:30:00", "2027-11-08T04:00:00");
        catalog.attachRealOffers(json.createArrayNode().add(ambiguous), "economy", 1);
        assertFalse(ambiguous.has("booking_offer_id"));
    }

    private FlightOfferCatalog.Offer attach(ObjectNode itinerary) {
        ArrayNode list = json.createArrayNode().add(itinerary);
        catalog.attachRealOffers(list, "economy", 1);
        return catalog.require(itinerary.path("booking_offer_id").asText());
    }

    private ObjectNode itinerary(String origin, String destination, String departure, String arrival) throws Exception {
        ObjectNode itinerary = (ObjectNode) json.readTree("""
                {"ignav_id":"test-offer","price":{"amount":120000,"currency":"KRW"},
                 "outbound":{"carrier":"연습항공","segments":[{"marketing_carrier_code":"PR","flight_number":"101"}]}}
                """);
        ObjectNode segment = (ObjectNode) itinerary.path("outbound").path("segments").get(0);
        segment.put("departure_airport", origin);
        segment.put("arrival_airport", destination);
        segment.put("departure_time_local", departure);
        segment.put("arrival_time_local", arrival);
        return itinerary;
    }
}
