package com.yadony.api.gppro;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * Vie privée : un justificatif en attente retiré (suppression logique) dont le fichier n'a pas pu être supprimé au
 * retrait reste atteint par le nettoyage planifié, qui le purge au passage suivant.
 */
@SpringBootTest
@ActiveProfiles("test")
class CompanyProofDocumentCleanupIT {

    @Autowired UserRepository users;
    @Autowired CompanyProofRepository proofs;
    @Autowired GpProDocumentRepository documents;
    @Autowired GpProDocumentService documentService;
    @Autowired GpProDocumentCleanupScheduler scheduler;
    @Autowired JdbcTemplate jdbc;
    @MockBean StorageService storage;

    private UUID userId;
    private UUID proofId;
    private UUID documentId;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM gp_pro_documents WHERE owner_id = ?", userId);
        jdbc.update("DELETE FROM company_proofs WHERE user_id = ?", userId);
        users.deleteById(userId);
    }

    @Test
    void softDeletedPendingProofKeepsItsFileOnFailureThenSchedulerPurgesIt() {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-proof-cleanup");
        u.setUsername("proofcleanup");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(new HashSet<>(Set.of(Role.TRAVELER)));
        u.setKycStatus(KycStatus.VERIFIED);
        userId = users.save(u).getId();
        proofId = proofs.saveAndFlush(new CompanyProofEntity(userId, null)).getId();
        GpProDocumentEntity doc = new GpProDocumentEntity();
        doc.setOwnerId(userId);
        doc.setCompanyProofId(proofId);
        doc.setDocType(GpProDocumentType.COMPANY_PROOF);
        doc.setStorageKey("gp_pro/u/stale.jpg");
        documentId = documents.saveAndFlush(doc).getId();
        // Le retrait a supprimé le justificatif logiquement ; le stockage est en panne à ce moment.
        jdbc.update("UPDATE company_proofs SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", proofId);
        doThrow(new IllegalStateException("R2 indisponible")).when(storage).deleteFile(anyString());

        int purgedAtRemoval = documentService.purgeAllOfCompanyProofsOf(userId);

        assertThat(purgedAtRemoval).isZero();
        assertThat(documents.findById(documentId).orElseThrow().getStorageKey()).isEqualTo("gp_pro/u/stale.jpg");

        Mockito.reset(storage);
        scheduler.run();

        verify(storage).deleteFile("gp_pro/u/stale.jpg");
        GpProDocumentEntity after = documents.findById(documentId).orElseThrow();
        assertThat(after.getStorageKey()).isNull();
        assertThat(after.getPurgedAt()).isNotNull();
    }
}
