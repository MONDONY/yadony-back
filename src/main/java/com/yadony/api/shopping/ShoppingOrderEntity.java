package com.yadony.api.shopping;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Commande passée chez le marchand pour une offre d'achat en ligne (V430) : numéro (facultatif depuis V449), montant,
 * suivi du transporteur et capture d'écran de la confirmation ({@code captureKey}, clé R2 sous {@code bids/}).
 */
@Entity
@Table(name = "shopping_orders")
@Where(clause = "deleted_at IS NULL")
public class ShoppingOrderEntity extends BaseEntity {

    @Column(name = "bid_id", nullable = false, updatable = false)
    private UUID bidId;

    @Column(name = "order_number", length = 80)
    private String orderNumber;

    @Column(name = "amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "expected_delivery_date")
    private LocalDate expectedDeliveryDate;

    @Column(name = "tracking_url", length = 500)
    private String trackingUrl;

    @Column(name = "capture_key", length = 300)
    private String captureKey;

    @Column(name = "capture_purged_at")
    private LocalDateTime capturePurgedAt;

    protected ShoppingOrderEntity() {
    }

    public ShoppingOrderEntity(UUID bidId, String orderNumber, BigDecimal amount, String currency) {
        this.bidId = bidId;
        this.orderNumber = orderNumber;
        this.amount = amount;
        this.currency = currency;
    }

    public UUID getBidId() { return bidId; }

    public String getOrderNumber() { return orderNumber; }
    public void setOrderNumber(String orderNumber) { this.orderNumber = orderNumber; }

    public BigDecimal getAmount() { return amount; }
    public void setAmount(BigDecimal amount) { this.amount = amount; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public LocalDate getExpectedDeliveryDate() { return expectedDeliveryDate; }
    public void setExpectedDeliveryDate(LocalDate expectedDeliveryDate) { this.expectedDeliveryDate = expectedDeliveryDate; }

    public String getTrackingUrl() { return trackingUrl; }
    public void setTrackingUrl(String trackingUrl) { this.trackingUrl = trackingUrl; }

    public String getCaptureKey() { return captureKey; }
    public void setCaptureKey(String captureKey) { this.captureKey = captureKey; }

    /** Même commande que celle-ci, à la capture près : renvoyée, elle a une nouvelle clé de stockage. */
    boolean isSamePurchase(ShoppingOrderEntity other) {
        return Objects.equals(orderNumber, other.orderNumber) && amount.compareTo(other.amount) == 0
                && currency.equals(other.currency) && Objects.equals(expectedDeliveryDate, other.expectedDeliveryDate)
                && Objects.equals(trackingUrl, other.trackingUrl);
    }

    public LocalDateTime getCapturePurgedAt() { return capturePurgedAt; }
    public void setCapturePurgedAt(LocalDateTime capturePurgedAt) { this.capturePurgedAt = capturePurgedAt; }
}
