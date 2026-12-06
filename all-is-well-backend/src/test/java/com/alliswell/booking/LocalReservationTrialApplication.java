package com.alliswell.booking;

import java.util.Map;

import com.alliswell.AllIsWellApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** Adds the synthetic confirmation route only when the local trial launcher is used. */
public final class LocalReservationTrialApplication {
    private LocalReservationTrialApplication() {}

    public static void main(String[] args) {
        var application = new SpringApplication(AllIsWellApplication.class);
        application.addInitializers(context -> {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("localTrial", Map.of(
                    "server.address", "127.0.0.1",
                    "server.port", "0",
                    "app.ignav.api-key", "",
                    "app.inicis.enabled", false)));
            ((GenericApplicationContext) context).registerBean("localTrialRoutes", RouterFunction.class,
                    () -> confirmationRoutes(context.getBean(ReservationService.class)));
        });
        application.run(args);
    }

    private static RouterFunction<ServerResponse> confirmationRoutes(ReservationService reservations) {
        return RouterFunctions.route()
                .POST("/api/reservations/holds/{holdId}/trial-confirm", request -> {
                    try {
                        return ServerResponse.ok().body(reservations.confirm(
                                request.headers().firstHeader("X-Queue-Token"), request.pathVariable("holdId")));
                    } catch (ReservationException exception) {
                        return ServerResponse.status(exception.status()).body(Map.of(
                                "error", exception.getMessage(), "code", exception.code()));
                    }
                })
                .build();
    }
}
