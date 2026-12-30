/*
 * SteVe - SteckdosenVerwaltung - https://github.com/steve-community/steve
 * Copyright (C) 2013-2026 SteVe Community Team
 * All Rights Reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package de.rwth.idsg.steve.service;

import de.rwth.idsg.steve.config.SteveProperties;
import de.rwth.idsg.steve.config.SteveProperties.Ocpp.BootConfigurationMode;
import de.rwth.idsg.steve.config.SteveProperties.Ocpp.ChangeConfigurationMode;
import de.rwth.idsg.steve.ocpp.OcppProtocol;
import de.rwth.idsg.steve.ocpp.OcppVersion;
import de.rwth.idsg.steve.repository.dto.BootRegistration;
import de.rwth.idsg.steve.repository.dto.UpdateChargeboxParams;
import de.rwth.idsg.steve.service.notification.OcppStationBootProcessed;
import de.rwth.idsg.steve.service.notification.OcppStationWebSocketConnected;
import ocpp.cs._2015._10.RegistrationStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class AutomaticGetConfigurationTest {

    private final SteveProperties properties = new SteveProperties();
    private final SteveProperties.Ocpp ocpp = properties.getOcpp();
    private final ChargePointServiceClient client = mock(ChargePointServiceClient.class);
    private final ChargePointConfigUpdater updater = new ChargePointConfigUpdater(properties, null, null, client);
    private final BootRegistration empty = new BootRegistration("Accepted", null, null, null, null, null);
    private final BootRegistration known = new BootRegistration("Accepted", "V", "M", "P", "B", "1");

    private OcppStationBootProcessed boot(BootRegistration previous, RegistrationStatus status) {
        var current = UpdateChargeboxParams.builder().chargeBoxId("station").ocppProtocol(OcppProtocol.V_16_SOAP)
            .vendor("V").model("M").pointSerial("P").boxSerial("B").fwVersion("1").build();
        return new OcppStationBootProcessed(previous, current, status);
    }

    @Test
    void bindsOverridesFromExternalProperties() {
        var source = new MapConfigurationPropertySource(Map.of(
            "steve.ocpp.get-configuration-on-connect", "false",
            "steve.ocpp.get-configuration-on-boot", "FIRST_OR_CHANGED",
            "steve.ocpp.get-configuration-after-change", "CHANGED_KEY"));
        var settings = new Binder(source).bind("steve.ocpp", SteveProperties.Ocpp.class).get();
        assertFalse(settings.isGetConfigurationOnConnect());
        assertEquals(BootConfigurationMode.FIRST_OR_CHANGED, settings.getGetConfigurationOnBoot());
        assertEquals(ChangeConfigurationMode.CHANGED_KEY, settings.getGetConfigurationAfterChange());
    }

    @Test
    void failedReadDoesNotCauseAnotherAttemptAtTheNextBoot() {
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.FIRST_OR_CHANGED);
        doThrow(new IllegalStateException("Station offline")).when(client).getConfiguration(any());
        updater.onBoot(boot(empty, RegistrationStatus.ACCEPTED));
        updater.onBoot(boot(known, RegistrationStatus.ACCEPTED));
        verify(client).getConfiguration(any());
    }

    @Test
    void communityDefaultsReadOnlyOnConnection() {
        updater.onBoot(boot(empty, RegistrationStatus.ACCEPTED));
        verifyNoInteractions(client);
        updater.getAllOcppConfigs(new OcppStationWebSocketConnected("station", OcppVersion.V_16));
        verify(client).getConfiguration(any());
    }

    @ParameterizedTest
    @EnumSource(value = RegistrationStatus.class, names = {"PENDING", "REJECTED"})
    void approvalAfterAnEarlierBootDoesNotTriggerAFirstRead(RegistrationStatus status) {
        for (var mode : List.of(BootConfigurationMode.FIRST, BootConfigurationMode.FIRST_OR_CHANGED)) {
            ocpp.setGetConfigurationOnBoot(mode);
            updater.onBoot(boot(empty, status));
            updater.onBoot(boot(known, RegistrationStatus.ACCEPTED));
        }
        verifyNoInteractions(client);
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.ALWAYS);
        updater.onBoot(boot(known, status));
        verifyNoInteractions(client);
        updater.onBoot(boot(known, RegistrationStatus.ACCEPTED));
        verify(client).getConfiguration(any());
    }

    @Test
    void reconnectsAndUnchangedBootsNeedNoReadEvenWithoutACachedConfiguration() {
        ocpp.setGetConfigurationOnConnect(false);
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.FIRST_OR_CHANGED);
        for (int i = 0; i < 2000; i++) {
            var id = "station-" + i;
            updater.getAllOcppConfigs(new OcppStationWebSocketConnected(id, OcppVersion.V_16));
            var current = UpdateChargeboxParams.builder().chargeBoxId(id).ocppProtocol(OcppProtocol.V_16_JSON)
                .vendor("V").model("M").pointSerial("P").boxSerial("B").fwVersion("1").build();
            updater.onBoot(new OcppStationBootProcessed(known, current, RegistrationStatus.ACCEPTED));
        }
        verifyNoInteractions(client);
    }

    @Test
    void firstOrChangedComparesOnlyReportedValues() {
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.FIRST_OR_CHANGED);
        updater.onBoot(boot(new BootRegistration("Accepted", "V", "M", null, null, null), RegistrationStatus.ACCEPTED));
        verifyNoInteractions(client);
        updater.onBoot(boot(empty, RegistrationStatus.ACCEPTED));
        updater.onBoot(boot(new BootRegistration("Accepted", "V", "M", "P", "B", "0"), RegistrationStatus.ACCEPTED));
        updater.onBoot(boot(new BootRegistration("Accepted", "V", "M", "P", "old", "1"), RegistrationStatus.ACCEPTED));
        verify(client, times(3)).getConfiguration(any());
    }

    @Test
    void connectionReadCoversImmediateBoot() {
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.ALWAYS);
        updater.getAllOcppConfigs(new OcppStationWebSocketConnected("station", OcppVersion.V_15));
        var current = UpdateChargeboxParams.builder().chargeBoxId("station")
            .ocppProtocol(OcppProtocol.V_15_JSON).build();
        updater.onBoot(new OcppStationBootProcessed(empty, current, RegistrationStatus.ACCEPTED));
        verify(client).getConfiguration(any());
    }

    @Test
    void octtAndOcpp12NeverRead() {
        ocpp.setGetConfigurationOnBoot(BootConfigurationMode.ALWAYS);
        updater.getAllOcppConfigs(new OcppStationWebSocketConnected("station", OcppVersion.V_12));
        var current = UpdateChargeboxParams.builder().chargeBoxId("station")
            .ocppProtocol(OcppProtocol.V_12_JSON).build();
        updater.onBoot(new OcppStationBootProcessed(empty, current, RegistrationStatus.ACCEPTED));
        ocpp.setOcttQuirksEnabled(true);
        updater.getAllOcppConfigs(new OcppStationWebSocketConnected("station", OcppVersion.V_16));
        updater.onBoot(boot(empty, RegistrationStatus.ACCEPTED));
        verifyNoInteractions(client);
    }
}
