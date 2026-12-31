package com.yadony.api.smsotp;

import jakarta.persistence.*;
import org.hibernate.annotations.DynamicUpdate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Entity
@Table(name = "sms_otp_tokens")
// N'écrit que les colonnes changées : la validation d'un code ne doit pas effacer un avis de livraison
// arrivé entre sa lecture et son enregistrement.
@DynamicUpdate
public class SmsOtpEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "phone_number", nullable = false, length = 20)
    private String phoneNumber;

    @Column(name = "code_hash", nullable = false, length = 60)
    private String codeHash;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    @Column(name = "used_at")
    private LocalDateTime usedAt;

    @Column(nullable = false)
    private int attempts = 0;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private CodeChannel channel = CodeChannel.SMS;

    /** Identifiant du message chez Meta ({@code wamid…}), pour relier ses avis de livraison. */
    @Column(name = "provider_message_id", length = 128)
    private String providerMessageId;

    /** {@code null} tant que Meta n'a rien dit, et toujours pour un SMS. */
    @Enumerated(EnumType.STRING)
    @Column(name = "delivery_status", length = 10)
    private CodeDeliveryStatus deliveryStatus;

    @Column(name = "delivery_error_code")
    private Integer deliveryErrorCode;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    public void onCreate() {
        createdAt = LocalDateTime.now(ZoneOffset.UTC);
    }

    public UUID getId() { return id; }
    public String getPhoneNumber() { return phoneNumber; }
    public void setPhoneNumber(String phoneNumber) { this.phoneNumber = phoneNumber; }
    public String getCodeHash() { return codeHash; }
    public void setCodeHash(String codeHash) { this.codeHash = codeHash; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getUsedAt() { return usedAt; }
    public void setUsedAt(LocalDateTime usedAt) { this.usedAt = usedAt; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
    public CodeChannel getChannel() { return channel; }
    public void setChannel(CodeChannel channel) { this.channel = channel; }
    public String getProviderMessageId() { return providerMessageId; }
    public void setProviderMessageId(String providerMessageId) { this.providerMessageId = providerMessageId; }
    public CodeDeliveryStatus getDeliveryStatus() { return deliveryStatus; }
    public Integer getDeliveryErrorCode() { return deliveryErrorCode; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
