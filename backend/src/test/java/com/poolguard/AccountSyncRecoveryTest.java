package com.poolguard;

import com.poolguard.adapter.*;
import com.poolguard.model.*;
import com.poolguard.repository.ManagedAccountRepository;
import com.poolguard.service.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AccountSyncRecoveryTest {
    ProjectAdapter adapter; ManagedAccountRepository repository; AccountSyncService sync;
    OperationLock lock; ManagedAccount account;
    @BeforeEach void setup() {
        adapter=mock(ProjectAdapter.class); repository=mock(ManagedAccountRepository.class);
        when(adapter.projectCode()).thenReturn("new-api"); when(adapter.enabled()).thenReturn(true);
        lock=new OperationLock(null,true);
        var policy = mock(ChannelPolicyService.class);
        when(policy.current()).thenReturn(new ChannelPolicyService.Config(null, "a"));
        sync = new AccountSyncService(new ProjectAdapterRegistry(List.of(adapter)), repository, policy,
            mock(org.springframework.transaction.PlatformTransactionManager.class));
        account=ManagedAccount.builder().id(UUID.randomUUID()).projectCode("new-api").externalAccountId("7")
            .emailMasked("test").model("m").status(AccountStatus.HEALTHY).build();
        when(repository.findByProjectCode("new-api")).thenAnswer(i -> account==null?List.of():List.of(account));
        when(repository.findByProjectCodeAndExternalAccountId("new-api","7")).thenAnswer(i -> Optional.ofNullable(account));
        when(repository.findById(any())).thenAnswer(i -> Optional.ofNullable(account));
        when(repository.save(any())).thenAnswer(i -> {account=i.getArgument(0);return account;});
    }
    void status(int status) {
        when(adapter.listAccounts()).thenReturn(List.of(new ProjectAdapter.ExternalAccount("7","test","m",status==1,List.of("m"),status)));
        try(var lease=lock.acquire()) { assertThat(sync.sync(lease).get(0).success()).isTrue(); }
        verify(adapter,never()).setSchedulable(anyString(),anyBoolean());
        verify(adapter,never()).ask(anyString(),anyString(),anyString());
    }
    @Test void autoDisabledThenEnabledRestoresOnlyMonitoring() {
        status(3);assertThat(account.getMonitoring()).isFalse();assertThat(account.getPauseCause()).isEqualTo("UPSTREAM_AUTO");
        status(3);assertThat(account.getPauseCause()).isEqualTo("UPSTREAM_AUTO");
        status(1);assertThat(account.getMonitoring()).isTrue();assertThat(account.getPauseCause()).isNull();
        assertThat(account.getPauseReason()).isNull();assertThat(account.getStatus()).isEqualTo(AccountStatus.UNTESTED);
        assertThat(account.getDisabledByGuard()).isFalse();assertThat(account.getUpstreamStatus()).isEqualTo(1);
    }
    @ParameterizedTest @ValueSource(strings={"MANUAL","LEGACY","UPSTREAM_MANUAL"})
    void upstreamChangesNeverOverrideAnExplicitOrUncertainPause(String cause) {
        account.setMonitoring(false);account.setPauseCause(cause);account.setPauseReason("preserve");
        status(3);status(2);status(1);
        assertThat(account.getMonitoring()).isFalse();assertThat(account.getPauseCause()).isEqualTo(cause);
        assertThat(account.getPauseReason()).isEqualTo("preserve");
    }
    @Test void conflictPauseResumesWhenDirectoryConfirmsChannelEnabled() {
        account.setMonitoring(false);account.setPauseCause("CONFLICT");account.setPauseReason("old receipt conflict");
        account.setFailStreak(0);account.setPassStreak(0);
        status(1);
        assertThat(account.getMonitoring()).isTrue();
        assertThat(account.getPauseCause()).isNull();
        assertThat(account.getPauseReason()).isNull();
        assertThat(account.getStatus()).isEqualTo(AccountStatus.UNTESTED);
    }
    @Test void manualDisableAfterAutomaticDisableCancelsAutomaticResume() {
        status(3);status(2);status(1);
        assertThat(account.getMonitoring()).isFalse();assertThat(account.getPauseCause()).isEqualTo("UPSTREAM_MANUAL");
    }
    @Test void isolationReceiptIsNeverTakenOverByDirectorySynchronization() {
        account.setDisabledByGuard(true);account.setGuardOperationId("receipt");
        status(2);status(3);status(1);
        assertThat(account.getMonitoring()).isTrue();assertThat(account.getDisabledByGuard()).isTrue();
        assertThat(account.getGuardOperationId()).isEqualTo("receipt");
    }
    @Test void newlyDiscoveredAutomaticallyDisabledChannelCanResume() {
        account=null;status(3);assertThat(account.getPauseCause()).isEqualTo("UPSTREAM_AUTO");
        status(1);assertThat(account.getMonitoring()).isTrue();
    }
    @Test void unknownLegacyPauseWithoutCauseDoesNotBecomeAutomatic() {
        account.setMonitoring(false);status(3);status(1);assertThat(account.getMonitoring()).isFalse();
    }
    @Test void statusPollingHonorsSchedulerSwitchAndBusyLease() {
        var settings=mock(SettingsService.class);var detection=mock(DetectionService.class);var syncSpy=spy(sync);
        var scheduler=new SchedulerService(settings,detection,syncSpy,lock);
        scheduler.syncNewApiStatus();verify(syncSpy,never()).sync(any(),any());
        when(settings.schedulerEnabled()).thenReturn(true);
        try(var lease=lock.acquire()) {scheduler.syncNewApiStatus();verify(syncSpy,never()).sync(any(),any());}
        try(var lease=lock.acquireBatch()) {scheduler.syncNewApiStatus();verify(syncSpy,never()).sync(any(),any());}
        when(adapter.listAccounts()).thenReturn(List.of(new ProjectAdapter.ExternalAccount("7","test","m",false,List.of(),3)));
        scheduler.syncNewApiStatus();verify(syncSpy).sync(any(),eq("new-api"));
        assertThat(account.getPauseCause()).isEqualTo("UPSTREAM_AUTO");verifyNoInteractions(detection);
    }
}
