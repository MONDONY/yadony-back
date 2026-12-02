package com.yadony.api.company;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.Where;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Magasin d'une société. Le numéro de téléphone ({@code phoneE164}) ne sort que vers la société elle-même et,
 * plus tard, vers l'expéditeur d'un colis : jamais dans un journal, un audit ni une réponse publique.
 */
@Entity
@Table(name = "company_stores")
@Where(clause = "deleted_at IS NULL")
public class StoreEntity extends BaseEntity {

    @Column(name = "company_id", nullable = false, updatable = false)
    private UUID companyId;

    @Column(name = "name", nullable = false, length = 80)
    private String name;

    @Column(name = "address_label", nullable = false, length = 500)
    private String addressLabel;

    @Column(name = "city", nullable = false, length = 120)
    private String city;

    @Column(name = "country", nullable = false, length = 2)
    private String country;

    @Column(name = "lat", nullable = false, precision = 9, scale = 6)
    private BigDecimal lat;

    @Column(name = "lng", nullable = false, precision = 9, scale = 6)
    private BigDecimal lng;

    @Column(name = "phone_e164", length = 16)
    private String phoneE164;

    @Column(name = "timezone", nullable = false, length = 64)
    private String timezone;

    /**
     * JSON normalisé par {@link StoreHours#toJson()}. {@code JSON} est obligatoire pour le jsonb : sans lui Hibernate
     * envoie un varchar que Postgres refuse (cf. AdminAlertEntity). Sous H2 (tests) la chaîne est relue entourée
     * d'une couche de guillemets : {@code StoreService} la retire.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "opening_hours", nullable = false, columnDefinition = "jsonb")
    private String openingHours;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private StoreStatus status = StoreStatus.ACTIVE;

    protected StoreEntity() {
        // Hibernate
    }

    public StoreEntity(UUID companyId, String name, String addressLabel, String city, String country,
                       BigDecimal lat, BigDecimal lng, String phoneE164, String timezone, String openingHours) {
        this.companyId = companyId;
        edit(name, addressLabel, city, country, lat, lng, phoneE164, timezone, openingHours);
    }

    public void edit(String name, String addressLabel, String city, String country, BigDecimal lat,
                     BigDecimal lng, String phoneE164, String timezone, String openingHours) {
        this.name = name;
        this.addressLabel = addressLabel;
        this.city = city;
        this.country = country;
        this.lat = lat;
        this.lng = lng;
        this.phoneE164 = phoneE164;
        this.timezone = timezone;
        this.openingHours = openingHours;
    }

    public void archive() {
        this.status = StoreStatus.ARCHIVED;
    }

    public UUID getCompanyId() { return companyId; }

    public String getName() { return name; }

    public String getAddressLabel() { return addressLabel; }

    public String getCity() { return city; }

    public String getCountry() { return country; }

    public BigDecimal getLat() { return lat; }

    public BigDecimal getLng() { return lng; }

    public String getPhoneE164() { return phoneE164; }

    public String getTimezone() { return timezone; }

    public String getOpeningHours() { return openingHours; }

    public StoreStatus getStatus() { return status; }
}
