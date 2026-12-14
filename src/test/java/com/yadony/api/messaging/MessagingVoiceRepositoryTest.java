package com.yadony.api.messaging;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Trace R2 des messages vocaux (V434) côté JPA. Les contraintes SQL (unicité, CHECK de durée) ne
 * sont pas rejouées ici : le profil test tourne sur H2 sans Flyway.
 */
@SpringBootTest
@ActiveProfiles("test")
class MessagingVoiceRepositoryTest {

    @Autowired MessagingVoiceRepository repo;

    private MessagingVoiceEntity save(UUID conversationId, UUID bidId, String messageId) {
        return repo.saveAndFlush(new MessagingVoiceEntity(conversationId, bidId, messageId, UUID.randomUUID(),
                "messaging/conv_x/" + messageId + "_voice.m4a", 12_000, 96_000));
    }

    @Test
    void findByConversationIdAndFirestoreMessageId_returnsTheVoiceOfThatMessage() {
        UUID conversationId = UUID.randomUUID();
        MessagingVoiceEntity saved = save(conversationId, UUID.randomUUID(), "msgAAA111");
        save(conversationId, UUID.randomUUID(), "msgBBB222");

        MessagingVoiceEntity found = repo.findByConversationIdAndFirestoreMessageId(conversationId, "msgAAA111")
                .orElseThrow();

        assertThat(found.getId()).isEqualTo(saved.getId());
        assertThat(found.getVoiceKey()).isEqualTo("messaging/conv_x/msgAAA111_voice.m4a");
        assertThat(found.getDurationMs()).isEqualTo(12_000);
        assertThat(found.getSizeBytes()).isEqualTo(96_000);
        assertThat(found.isPurged()).isFalse();
        assertThat(repo.findByConversationIdAndFirestoreMessageId(UUID.randomUUID(), "msgAAA111")).isEmpty();
    }

    @Test
    void findLiveByBidId_listsOnlyVoicesNotYetPurged() {
        UUID bidId = UUID.randomUUID();
        MessagingVoiceEntity live = save(UUID.randomUUID(), bidId, "live000001");
        MessagingVoiceEntity purged = save(UUID.randomUUID(), bidId, "purged00001");
        purged.markPurged(LocalDateTime.now(ZoneOffset.UTC));
        repo.saveAndFlush(purged);
        save(UUID.randomUUID(), UUID.randomUUID(), "otherbid001");

        assertThat(repo.findLiveByBidId(bidId)).extracting(MessagingVoiceEntity::getId).containsExactly(live.getId());
    }

    @Test
    void findBidIdsWithLiveVoices_ignoresPurgedAndSoftDeletedRows() {
        UUID liveBid = UUID.randomUUID(), purgedBid = UUID.randomUUID(), deletedBid = UUID.randomUUID();
        save(UUID.randomUUID(), liveBid, "livebid0001");
        MessagingVoiceEntity purged = save(UUID.randomUUID(), purgedBid, "purgedbid01");
        purged.markPurged(LocalDateTime.now(ZoneOffset.UTC));
        repo.saveAndFlush(purged);
        MessagingVoiceEntity deleted = save(UUID.randomUUID(), deletedBid, "deletedbid1");
        deleted.softDelete();
        repo.saveAndFlush(deleted);

        assertThat(repo.findBidIdsWithLiveVoices()).contains(liveBid).doesNotContain(purgedBid, deletedBid);
    }

    @Test
    void markPurged_keepsTheDateOfTheFirstPurge() {
        MessagingVoiceEntity voice = save(UUID.randomUUID(), UUID.randomUUID(), "twice000001");
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 10, 0);

        voice.markPurged(first);
        voice.markPurged(first.plusDays(3));

        assertThat(voice.getPurgedAt()).isEqualTo(first);
        assertThat(voice.isPurged()).isTrue();
    }

    @Test
    void findByConversationId_includesPurgedVoices() {
        UUID conversationId = UUID.randomUUID();
        save(conversationId, UUID.randomUUID(), "conv0000001");
        MessagingVoiceEntity purged = save(conversationId, UUID.randomUUID(), "conv0000002");
        purged.markPurged(LocalDateTime.now(ZoneOffset.UTC));
        repo.saveAndFlush(purged);

        assertThat(repo.findByConversationId(conversationId)).hasSize(2);
    }
}
