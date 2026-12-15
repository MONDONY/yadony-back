package com.yadony.api.shopping;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Article de la sélection joint à une demande d'achat en ligne (V435) : nom, prix facultatif (toujours avec sa devise),
 * lien de la page de l'article chez le marchand et photo ({@code imageKey}, clé R2 sous {@code bids/{senderId}/}).
 * Ce que le voyageur voit avant d'accepter. Une reprise de la demande supprime en douceur les anciens articles et les
 * détache de leur image ({@link #retire()}) : plus revendiquée, une image qui ne resert pas devient orpheline.
 * Quantité (1 à 99, 1 par défaut) et précisions (taille, couleur ou détail, 120 caractères au plus) : V436, lot 2c.
 *
 * <p>{@link #toString()} ne montre ni nom, ni lien, ni précisions : ils ne doivent jamais finir dans un journal.
 */
@Entity
@Table(name = "shopping_parcel_items")
@Where(clause = "deleted_at IS NULL")
public class ShoppingParcelItemEntity extends BaseEntity {

    @Column(name = "bid_id", nullable = false, updatable = false)
    private UUID bidId;

    @Column(name = "position", nullable = false)
    private short position;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "price_amount", precision = 12, scale = 2)
    private BigDecimal priceAmount;

    @Column(name = "price_currency", length = 3)
    private String priceCurrency;

    @Column(name = "product_url", nullable = false, length = 500)
    private String productUrl;

    @Column(name = "image_key", length = 300)
    private String imageKey;

    @Column(name = "image_purged_at")
    private LocalDateTime imagePurgedAt;

    /** Valeur Java par défaut : jamais de NULL inséré, même sur une base créée par Hibernate (H2 des tests). */
    @Column(name = "quantity", nullable = false)
    private short quantity = 1;

    @Column(name = "options", length = 120)
    private String options;

    /** Boutique de la vitrine d'où vient l'article (V437) ; nul pour un « Autre site » ou un ancien build. */
    @Column(name = "merchant_code", length = 40)
    private String merchantCode;

    protected ShoppingParcelItemEntity() {
    }

    public ShoppingParcelItemEntity(UUID bidId, int position, String name, String productUrl) {
        this.bidId = bidId;
        this.position = (short) position;
        this.name = name;
        this.productUrl = productUrl;
    }

    /** Retrait à la reprise de la demande : supprimé en douceur et détaché de son image (plus revendiquée). */
    public void retire() {
        this.imageKey = null;
        softDelete();
    }

    public UUID getBidId() { return bidId; }

    public int getPosition() { return position; }

    public String getName() { return name; }

    public BigDecimal getPriceAmount() { return priceAmount; }
    public void setPriceAmount(BigDecimal priceAmount) { this.priceAmount = priceAmount; }

    public String getPriceCurrency() { return priceCurrency; }
    public void setPriceCurrency(String priceCurrency) { this.priceCurrency = priceCurrency; }

    public String getProductUrl() { return productUrl; }

    public String getImageKey() { return imageKey; }
    public void setImageKey(String imageKey) { this.imageKey = imageKey; }

    public LocalDateTime getImagePurgedAt() { return imagePurgedAt; }
    public void setImagePurgedAt(LocalDateTime imagePurgedAt) { this.imagePurgedAt = imagePurgedAt; }

    public int getQuantity() { return quantity; }
    /** Quantité déjà contrôlée (1 à 99) par {@code ShoppingGateAdapter} ; la base la borne aussi (CHECK). */
    public void setQuantity(int quantity) { this.quantity = (short) quantity; }

    public String getOptions() { return options; }
    public void setOptions(String options) { this.options = options; }

    public String getMerchantCode() { return merchantCode; }
    public void setMerchantCode(String merchantCode) { this.merchantCode = merchantCode; }

    @Override
    public String toString() {
        return "ShoppingParcelItem[id=" + getId() + ", bidId=" + bidId + ", position=" + position + "]";
    }
}
