package dev.bullvane.oms.api;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Request and response bodies. Money and prices are decimal strings in rupees, never floats. */
public final class Dtos {

    private Dtos() {
    }

    public record SignupRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Size(max = 60) String displayName) {
    }

    public record LoginRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank String refreshToken) {
    }

    public record UserView(long id, String email, String displayName, String role) {
    }

    public record AuthResponse(String accessToken, String refreshToken, long expiresIn, UserView user) {
    }

    public record PlaceOrderRequest(
            @NotBlank @Size(max = 16) String symbol,
            @NotNull @Pattern(regexp = "BUY|SELL") String side,
            @NotNull @Pattern(regexp = "LIMIT|MARKET") String type,
            @Pattern(regexp = "GTC|IOC|FOK") String tif,
            BigDecimal price,
            @Min(1) @Max(10_000_000) long qty) {
    }

    public record OrderView(long id, String symbol, String side, String type, String tif, String price,
                            long qty, long filledQty, String avgPrice, String status, String reason,
                            String reserved, String reserveAsset, Instant createdAt, Instant updatedAt,
                            boolean cancelRequested) {
    }

    public record FillView(long id, long orderId, String symbol, String side, String price, long qty,
                           String fee, String liquidity, long tradeId, Instant time) {
    }

    public record BalanceView(String asset, String available, String reserved, String total) {
    }

    /** {@code haltReason} PRICE_BAND or MANUAL while halted; {@code haltedUntil} when a price-band halt ends. */
    public record SymbolView(String symbol, String name, String refPrice, String lastPrice, String status,
                             String haltReason, Instant haltedUntil) {
    }

    public record PostingView(String account, String asset, String amount) {
    }

    public record JournalView(long id, String type, String eventRef, Long orderId, String description,
                              Instant time, List<PostingView> postings) {
    }

    public record ErrorBody(Error error) {
        public record Error(String code, String message) {
        }
    }
}
