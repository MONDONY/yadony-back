package com.yadony.api.rewards;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Réglages des récompenses de parrainage : UNE seule ligne, {@code id = 1} (contrainte de V442). La ligne
 * n'est jamais supprimée, d'où l'absence de {@code deleted_at}. La devise du solde est toujours l'euro :
 * elle n'a pas de colonne.
 */
@Entity
@Table(name = "reward_settings")
public class RewardSettingsEntity {

    public static final Short SINGLETON_ID = 1;

    @Id
    @Column(nullable = false, updatable = false)
    private Short id = SINGLETON_ID;

    @Column(name = "wallet_amount", nullable = false, precision = 8, scale = 2)
    private BigDecimal walletAmount;

    @Column(name = "discount_percent", nullable = false)
    private Integer discountPercent;

    @Column(name = "welcome_percent", nullable = false)
    private Integer welcomePercent;

    @Column(name = "code_validity_months", nullable = false)
    private Integer codeValidityMonths;

    @Column(name = "max_rewarded_referees", nullable = false)
    private Integer maxRewardedReferees;

    @Column(name = "fee_discount_enabled", nullable = false)
    private Boolean feeDiscountEnabled;

    @Column(name = "monthly_budget_eur", precision = 10, scale = 2)
    private BigDecimal monthlyBudgetEur;

    @Column(name = "budget_alert_percent", nullable = false)
    private Integer budgetAlertPercent;

    @Column(name = "updated_by")
    private UUID updatedBy;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now(ZoneOffset.UTC);

    protected RewardSettingsEntity() {
        // Hibernate
    }

    /** Valeurs du déploiement, identiques à celles de V442 : 5,00 EUR, 5 %, 5 %, 6 mois, 50 filleuls. */
    public static RewardSettingsEntity defaults() {
        RewardSettingsEntity e = new RewardSettingsEntity();
        e.walletAmount = new BigDecimal("5.00");
        e.discountPercent = 5;
        e.welcomePercent = 5;
        e.codeValidityMonths = 6;
        e.maxRewardedReferees = 50;
        e.feeDiscountEnabled = false;
        e.monthlyBudgetEur = null;
        e.budgetAlertPercent = 80;
        return e;
    }

    public Short getId() { return id; }
    public BigDecimal getWalletAmount() { return walletAmount; }
    public void setWalletAmount(BigDecimal walletAmount) { this.walletAmount = walletAmount; }
    public Integer getDiscountPercent() { return discountPercent; }
    public void setDiscountPercent(Integer discountPercent) { this.discountPercent = discountPercent; }
    public Integer getWelcomePercent() { return welcomePercent; }
    public void setWelcomePercent(Integer welcomePercent) { this.welcomePercent = welcomePercent; }
    public Integer getCodeValidityMonths() { return codeValidityMonths; }
    public void setCodeValidityMonths(Integer codeValidityMonths) { this.codeValidityMonths = codeValidityMonths; }
    public Integer getMaxRewardedReferees() { return maxRewardedReferees; }
    public void setMaxRewardedReferees(Integer maxRewardedReferees) { this.maxRewardedReferees = maxRewardedReferees; }
    public Boolean getFeeDiscountEnabled() { return feeDiscountEnabled; }
    public void setFeeDiscountEnabled(Boolean feeDiscountEnabled) { this.feeDiscountEnabled = feeDiscountEnabled; }
    public BigDecimal getMonthlyBudgetEur() { return monthlyBudgetEur; }
    public void setMonthlyBudgetEur(BigDecimal monthlyBudgetEur) { this.monthlyBudgetEur = monthlyBudgetEur; }
    public Integer getBudgetAlertPercent() { return budgetAlertPercent; }
    public void setBudgetAlertPercent(Integer budgetAlertPercent) { this.budgetAlertPercent = budgetAlertPercent; }
    public UUID getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(UUID updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
