package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code ShoppingGate.requireEnabledFor} : interrupteur global ET compte autorisé (drapeau PostHog quand le filtre est
 * allumé). Un compte refusé reçoit exactement le refus de l'interrupteur éteint : 404 {@code feature-disabled}, même
 * clé de message, rien qui trahisse la fonction.
 */
@DisplayName("ShoppingGate.requireEnabledFor : interrupteur puis compte, même 404 feature-disabled")
class ShoppingGateAccountTest {

    private static final String TESTER = "uid-testeur";
    private static final String OTHER = "uid-autre-compte";

    private final ShoppingAccountGate accounts = mock(ShoppingAccountGate.class);

    private ShoppingGateAdapter gate(boolean enabled) {
        return new ShoppingGateAdapter(new ShoppingProperties(enabled, 2, 60, 30, 10, 25, true, true),
                mock(ShoppingParcelRepository.class), mock(ShoppingParcelItemRepository.class),
                mock(ShoppingViewService.class), mock(ShoppingMerchantCatalog.class), accounts);
    }

    private static void assertFeatureDisabled(YadonyBusinessException e) {
        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getErrorCode()).isEqualTo("feature-disabled");
    }

    @Test
    @DisplayName("interrupteur éteint : 404, le compte n'est même pas regardé (aucun appel PostHog)")
    void switchOff_refusesWithoutAskingForTheAccount() {
        when(accounts.allows(any())).thenReturn(true);

        assertThatThrownBy(() -> gate(false).requireEnabledFor(TESTER))
                .isInstanceOfSatisfying(YadonyBusinessException.class, ShoppingGateAccountTest::assertFeatureDisabled);
        verify(accounts, never()).allows(any());
    }

    @Test
    @DisplayName("interrupteur allumé, compte autorisé : passe")
    void switchOn_allowedAccount_passes() {
        when(accounts.allows(TESTER)).thenReturn(true);

        assertThatCode(() -> gate(true).requireEnabledFor(TESTER)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("interrupteur allumé, compte hors drapeau : le même 404 feature-disabled que l'interrupteur éteint")
    void switchOn_refusedAccount_sameRefusalAsSwitchOff() {
        when(accounts.allows(OTHER)).thenReturn(false);

        YadonyBusinessException refused = catchRefusal(() -> gate(true).requireEnabledFor(OTHER));
        YadonyBusinessException switchOff = catchRefusal(() -> gate(false).requireEnabledFor(OTHER));

        assertFeatureDisabled(refused);
        assertThat(refused.getErrorCode()).isEqualTo(switchOff.getErrorCode());
        assertThat(refused.getTitle()).isEqualTo(switchOff.getTitle());
        assertThat(refused.getMessage()).isEqualTo(switchOff.getMessage());
        assertThat(refused.getStatus()).isEqualTo(switchOff.getStatus());
    }

    @Test
    @DisplayName("l'interrupteur seul (requireEnabled) ne regarde jamais le compte")
    void requireEnabled_neverAsksForTheAccount() {
        assertThatCode(() -> gate(true).requireEnabled()).doesNotThrowAnyException();
        verify(accounts, never()).allows(any());
    }

    private static YadonyBusinessException catchRefusal(Runnable call) {
        try {
            call.run();
        } catch (YadonyBusinessException e) {
            return e;
        }
        throw new AssertionError("refus attendu");
    }
}
