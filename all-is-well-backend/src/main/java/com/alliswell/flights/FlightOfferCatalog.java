package com.alliswell.flights;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class FlightOfferCatalog {
    private static final long OFFER_TTL_SECONDS = 15 * 60;
    private static final int MAX_OFFERS = 10_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final Set<String> KOREAN_AIRPORTS = Set.of(
            "ICN", "GMP", "PUS", "CJU", "TAE", "CJJ", "KWJ", "RSU", "USN",
            "KPO", "HIN", "KUV", "WJU", "MWX", "YNY");
    private static final Map<String, String> AIRPORT_TIMEZONES = Map.ofEntries(
            Map.entry("NRT", "Asia/Tokyo"), Map.entry("HND", "Asia/Tokyo"),
            Map.entry("KIX", "Asia/Tokyo"), Map.entry("FUK", "Asia/Tokyo"),
            Map.entry("CTS", "Asia/Tokyo"), Map.entry("NGO", "Asia/Tokyo"), Map.entry("OKA", "Asia/Tokyo"),
            Map.entry("PEK", "Asia/Shanghai"), Map.entry("PKX", "Asia/Shanghai"),
            Map.entry("PVG", "Asia/Shanghai"), Map.entry("SHA", "Asia/Shanghai"),
            Map.entry("CAN", "Asia/Shanghai"), Map.entry("SZX", "Asia/Shanghai"),
            Map.entry("TPE", "Asia/Taipei"), Map.entry("TSA", "Asia/Taipei"),
            Map.entry("HKG", "Asia/Hong_Kong"), Map.entry("MFM", "Asia/Macau"),
            Map.entry("BKK", "Asia/Bangkok"), Map.entry("DMK", "Asia/Bangkok"),
            Map.entry("SIN", "Asia/Singapore"), Map.entry("KUL", "Asia/Kuala_Lumpur"),
            Map.entry("MNL", "Asia/Manila"), Map.entry("CEB", "Asia/Manila"),
            Map.entry("HAN", "Asia/Ho_Chi_Minh"), Map.entry("SGN", "Asia/Ho_Chi_Minh"),
            Map.entry("DAD", "Asia/Ho_Chi_Minh"),
            Map.entry("JFK", "America/New_York"), Map.entry("EWR", "America/New_York"),
            Map.entry("BOS", "America/New_York"), Map.entry("IAD", "America/New_York"),
            Map.entry("ORD", "America/Chicago"), Map.entry("DFW", "America/Chicago"),
            Map.entry("DEN", "America/Denver"), Map.entry("LAX", "America/Los_Angeles"),
            Map.entry("SFO", "America/Los_Angeles"), Map.entry("SEA", "America/Los_Angeles"),
            Map.entry("LAS", "America/Los_Angeles"), Map.entry("HNL", "Pacific/Honolulu"),
            Map.entry("LHR", "Europe/London"), Map.entry("CDG", "Europe/Paris"),
            Map.entry("FRA", "Europe/Berlin"), Map.entry("AMS", "Europe/Amsterdam"),
            Map.entry("FCO", "Europe/Rome"), Map.entry("DXB", "Asia/Dubai"),
            Map.entry("DOH", "Asia/Qatar"), Map.entry("SYD", "Australia/Sydney"),
            Map.entry("MEL", "Australia/Melbourne"), Map.entry("BNE", "Australia/Brisbane"),
            Map.entry("AKL", "Pacific/Auckland"));
    private final Clock clock;
    private final Map<String, Offer> active = new LinkedHashMap<>();

    @Autowired
    public FlightOfferCatalog() {
        this(Clock.system(FlightLookup.SEOUL));
    }

    FlightOfferCatalog(Clock clock) {
        this.clock = clock.withZone(FlightLookup.SEOUL);
    }

    public synchronized Offer require(String offerId) {
        Offer offer = active.get(offerId);
        if (offer == null || !offer.expiresAt().isAfter(clock.instant())
                || !offer.departureAt().isAfter(clock.instant())) {
            throw new ResponseStatusException(HttpStatus.GONE,
                    "예약용 조회 정보가 만료됐어요. 항공권을 다시 검색해 주세요.");
        }
        return offer;
    }

    void attachRealOffers(JsonNode itineraries, String cabin, int passengers) {
        for (JsonNode itinerary : itineraries) {
            if (itinerary instanceof ObjectNode entry) {
                Offer offer = realOffer(entry, cabin, passengers);
                if (offer != null) {
                    entry.put("booking_offer_id", register(offer));
                }
            }
        }
    }

    private Offer realOffer(JsonNode itinerary, String cabin, int passengers) {
        JsonNode leg = itinerary.path("outbound");
        JsonNode segments = leg.path("segments");
        JsonNode price = itinerary.path("price");
        String originalId = itinerary.path("ignav_id").asText("");
        String currency = price.path("currency").asText("");
        if (originalId.isBlank() || !segments.isArray() || segments.isEmpty()
                || !price.path("amount").isNumber() || !validCurrency(currency)) {
            return null;
        }

        try {
            BigDecimal fare = price.path("amount").decimalValue();
            if (fare.signum() <= 0 || fare.compareTo(BigDecimal.valueOf(1_000_000_000L)) > 0) {
                return null;
            }
            JsonNode first = segments.get(0);
            JsonNode last = segments.get(segments.size() - 1);
            LocalDateTime departure = LocalDateTime.parse(first.path("departure_time_local").asText());
            LocalDateTime arrival = LocalDateTime.parse(last.path("arrival_time_local").asText());
            Instant departureAt = segmentInstant(first, departure, "departure");
            if (departureAt == null || !departureAt.isAfter(clock.instant())) {
                return null;
            }
            List<String> flightNumbers = new ArrayList<>();
            List<String> inventory = new ArrayList<>();
            for (JsonNode segment : segments) {
                String number = segment.path("marketing_carrier_code").asText("")
                        + segment.path("flight_number").asText("");
                if (!number.isBlank()) {
                    flightNumbers.add(number);
                }
                inventory.add(String.join("|", segment.path("departure_airport").asText(""),
                        segment.path("arrival_airport").asText(""),
                        segment.path("departure_time_local").asText(""),
                        segment.path("arrival_time_local").asText(""), number));
            }
            String airline = leg.path("carrier").asText(
                    first.path("operating_carrier_name").asText("항공사 정보 없음"));
            Integer duration = leg.path("duration_minutes").canConvertToInt()
                    ? leg.path("duration_minutes").asInt() : null;
            Instant arrivalAt = segmentInstant(last, arrival, "arrival");
            if (arrivalAt == null) {
                arrivalAt = arrivalFromDuration(departureAt, duration);
            }
            if (arrivalAt != null && !arrivalAt.isAfter(departureAt)) {
                arrivalAt = null;
            }
            String flightKey = "real-" + hash(cabin + "|" + String.join(";", inventory));
            String route = first.path("departure_airport").asText()
                    + " → " + last.path("arrival_airport").asText();
            return new Offer(offerId(), flightKey, "real", originalId, airline, String.join(", ", flightNumbers),
                    route, departure.toLocalDate().toString(), departure.format(TIME), arrival.format(TIME),
                    daysBetween(departure, arrival), duration, cabin, passengers, fare, currency,
                    departureAt, offerExpiry(departureAt), layout(cabin, currency), arrivalAt);
        } catch (java.time.DateTimeException error) {
            return null;
        }
    }

    private static Instant segmentInstant(JsonNode segment, LocalDateTime local, String endpoint) {
        String utc = segment.path(endpoint + "_time_utc").asText("");
        if (!utc.isBlank()) {
            try {
                return OffsetDateTime.parse(utc).toInstant();
            } catch (java.time.DateTimeException noOffset) {
                // The explicitly named UTC field can also contain an ISO value without its Z suffix.
                return LocalDateTime.parse(utc).toInstant(ZoneOffset.UTC);
            }
        }
        String zoneName = segment.path(endpoint + "_timezone").asText("");
        if (zoneName.isBlank()) {
            String airport = segment.path(endpoint + "_airport").asText("");
            zoneName = KOREAN_AIRPORTS.contains(airport) ? FlightLookup.SEOUL.getId()
                    : AIRPORT_TIMEZONES.get(airport);
        }
        if (zoneName == null || zoneName.isBlank()) {
            return null;
        }
        var offsets = ZoneId.of(zoneName).getRules().getValidOffsets(local);
        // Do not guess during an ambiguous or nonexistent daylight-saving local time.
        return offsets.size() == 1 ? local.toInstant(offsets.get(0)) : null;
    }

    private static Instant arrivalFromDuration(Instant departure, Integer durationMinutes) {
        return departure != null && durationMinutes != null && durationMinutes > 0 && durationMinutes <= 10_080
                ? departure.plusSeconds(durationMinutes * 60L) : null;
    }

    private static Map<String, Integer> layout(String cabin, String currency) {
        int rows = switch (cabin) {
            case "premium_economy" -> 12;
            case "business" -> 8;
            case "first" -> 4;
            default -> 25;
        };
        String columns = switch (cabin) {
            case "business" -> "ACDF";
            case "first" -> "AF";
            default -> "ABCDEF";
        };
        var seats = new LinkedHashMap<String, Integer>();
        for (int row = 1; row <= rows; row++) {
            int fee = 0;
            if ("economy".equals(cabin) && "KRW".equals(currency)) {
                fee = row <= 3 ? 15_000 : row == 11 || row == 12 ? 10_000 : 0;
            }
            for (int column = 0; column < columns.length(); column++) {
                seats.put(row + String.valueOf(columns.charAt(column)), fee);
            }
        }
        return Map.copyOf(seats);
    }

    private synchronized String register(Offer offer) {
        if (active.size() >= MAX_OFFERS) {
            Instant now = clock.instant();
            active.values().removeIf(value -> !value.expiresAt().isAfter(now));
        }
        if (active.size() >= MAX_OFFERS) {
            active.remove(active.keySet().iterator().next());
        }
        active.put(offer.id(), offer);
        return offer.id();
    }

    private Instant offerExpiry(Instant departure) {
        Instant expiry = clock.instant().plusSeconds(OFFER_TTL_SECONDS);
        return departure.isBefore(expiry) ? departure : expiry;
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required", error);
        }
    }

    private static String offerId() {
        return UUID.randomUUID().toString();
    }

    private static boolean validCurrency(String code) {
        try {
            Currency.getInstance(code);
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static int daysBetween(LocalDateTime departure, LocalDateTime arrival) {
        return (int) ChronoUnit.DAYS.between(departure.toLocalDate(), arrival.toLocalDate());
    }

    public record Offer(String id, String flightKey, String kind, String flightId, String airline,
                        String flightNums, String route, String date, String depTime, String arrTime, int dayDiff,
                        Integer durationMin, String cabin, int passengers, BigDecimal fare, String currency,
                        Instant departureAt, Instant expiresAt, Map<String, Integer> seats, Instant arrivalAt) {
        public Offer(String id, String flightKey, String kind, String flightId, String airline,
                     String flightNums, String route, String date, String depTime, String arrTime, int dayDiff,
                     Integer durationMin, String cabin, int passengers, BigDecimal fare, String currency,
                     Instant departureAt, Instant expiresAt, Map<String, Integer> seats) {
            this(id, flightKey, kind, flightId, airline, flightNums, route, date, depTime, arrTime, dayDiff,
                    durationMin, cabin, passengers, fare, currency, departureAt, expiresAt, seats,
                    arrivalFromDuration(departureAt, durationMin));
        }
    }
}
