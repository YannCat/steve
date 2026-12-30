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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import de.rwth.idsg.steve.SteveException;
import de.rwth.idsg.steve.config.SteveProperties;
import de.rwth.idsg.steve.config.SteveProperties.Ocpp.BootConfigurationMode;
import de.rwth.idsg.steve.ocpp.OcppTransport;
import de.rwth.idsg.steve.ocpp.OcppVersion;
import de.rwth.idsg.steve.ocpp.ws.pipeline.AfterResponse;
import de.rwth.idsg.steve.service.notification.OcppStationBootProcessed;
import de.rwth.idsg.steve.service.notification.OcppStationSecurityBasicAuthChanged;
import de.rwth.idsg.steve.service.notification.OcppStationSecurityProfileChanged;
import de.rwth.idsg.steve.service.notification.OcppStationWebSocketConnected;
import de.rwth.idsg.steve.web.dto.RestCallback;
import de.rwth.idsg.steve.web.dto.ocpp.ChangeConfigurationParams;
import de.rwth.idsg.steve.web.dto.ocpp.GetConfigurationParams;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import ocpp.cp._2015._10.ConfigurationStatus;
import ocpp.cs._2015._10.RegistrationStatus;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

import static de.rwth.idsg.steve.web.dto.ocpp.ConfigurationKeyEnum.AuthorizationKey;
import static de.rwth.idsg.steve.web.dto.ocpp.ConfigurationKeyEnum.SecurityProfile;

/**
 * Is excluded from test profile in order to not confuse ITs in {@link de.rwth.idsg.steve.certification.ocpp16} package.
 */
@Slf4j
@Component
@Profile("!test")
@RequiredArgsConstructor
public class ChargePointConfigUpdater {

    private final SteveProperties steveProperties;
    private final ChargePointService chargePointService;

    // use this when we need to wait for the response to process it
    private final OcppOperationsService ocppOperationsService;
    // use this when fire-and-forget: no need to wait for or to process the response
    private final ChargePointServiceClient chargePointServiceClient;

    private final Cache<String, Boolean> connectionReads = CacheBuilder.newBuilder()
        .expireAfterWrite(Duration.ofSeconds(10))
        .build();

    @EventListener
    public void getAllOcppConfigs(OcppStationWebSocketConnected notification) {
        var ocpp = steveProperties.getOcpp();
        if (!ocpp.isGetConfigurationOnConnect() || ocpp.isOcttQuirksEnabled()
                || notification.getOcppVersion() == OcppVersion.V_12) {
            return;
        }

        var id = notification.getChargeBoxId();
        if (ocpp.getGetConfigurationOnBoot() != BootConfigurationMode.DISABLED) {
            connectionReads.put(id, true);
        }
        requestConfiguration(id);
    }

    @EventListener
    public void onBoot(OcppStationBootProcessed boot) {
        var ocpp = steveProperties.getOcpp();
        var mode = ocpp.getGetConfigurationOnBoot();
        var current = boot.current();
        var protocol = current.getOcppProtocol();
        if (mode == BootConfigurationMode.DISABLED || boot.status() != RegistrationStatus.ACCEPTED
                || ocpp.isOcttQuirksEnabled()
                || protocol.getVersion() == OcppVersion.V_12) {
            return;
        }

        var id = current.getChargeBoxId();
        if (protocol.getTransport() == OcppTransport.JSON && ocpp.isGetConfigurationOnConnect()
                && connectionReads.asMap().remove(id) != null) {
            return;
        }

        // Pending and rejected boots also populate these fields. Approval alone is not a new first boot.
        var previous = boot.previous();
        boolean first = previous.vendor() == null && previous.model() == null;
        boolean refresh = switch (mode) {
            case DISABLED -> false;
            case ALWAYS -> true;
            case FIRST -> first;
            case FIRST_OR_CHANGED -> first
                || changed(previous.vendor(), current.getVendor())
                || changed(previous.model(), current.getModel())
                || changed(previous.pointSerial(), current.getPointSerial())
                || changed(previous.boxSerial(), current.getBoxSerial())
                || changed(previous.firmwareVersion(), current.getFwVersion());
        };
        if (refresh) {
            if (protocol.getTransport() == OcppTransport.JSON) {
                AfterResponse.register(() -> requestConfiguration(id));
            } else {
                requestConfiguration(id);
            }
        }
    }

    // An omitted optional field, or its reappearance, is not evidence of a replacement.
    private static boolean changed(String previous, String current) {
        return StringUtils.isNotBlank(previous) && StringUtils.isNotBlank(current) && !previous.equals(current);
    }

    private void requestConfiguration(String chargeBoxId) {
        try {
            var params = new GetConfigurationParams();
            params.setChargeBoxIdList(List.of(chargeBoxId));
            chargePointServiceClient.getConfiguration(params);
        } catch (Exception e) {
            log.error("Failed to request configuration for '{}'", chargeBoxId, e);
        }
    }

    /**
     * Needs to be blocking, must not be Async
     */
    @EventListener
    public void tryToChangeSecurityProfileAtStation(OcppStationSecurityProfileChanged event) {
        tryToChangeConfiguration(event.chargeBoxId(), SecurityProfile.value(), String.valueOf(event.newSecurityProfile().getValue()));
    }

    /**
     * Needs to be blocking, must not be Async
     */
    @EventListener
    public void tryToChangeAuthorizationKeyAtStation(OcppStationSecurityBasicAuthChanged event) {
        tryToChangeConfiguration(event.chargeBoxId(), AuthorizationKey.value(), event.newRawPassword());
    }

    private void tryToChangeConfiguration(String chargeBoxId, String configKey, String configValue) {
        log.debug("Trying to change config '{}' at station={}", configKey, chargeBoxId);

        var params = new ChangeConfigurationParams();
        params.setChargeBoxIdList(List.of(chargeBoxId));
        params.setKeyType(ChangeConfigurationParams.ConfigurationKeyType.PREDEFINED);
        params.setConfKey(configKey);
        params.setValue(configValue);

        final String prefix = "Database updated, but";

        try {
            RestCallback<ConfigurationStatus> callback = ocppOperationsService.changeConfiguration(params);
            if (!callback.isFinished()) {
                throw new SteveException("%s timed out while applying ChangeConfiguration for key '%s' at station '%s'".formatted(prefix, configKey, chargeBoxId));
            }

            var exception = callback.getExceptionsByChargeBoxId().get(chargeBoxId);
            if (exception != null) {
                throw new SteveException("%s failed to apply ChangeConfiguration for key '%s' at station '%s'".formatted(prefix, configKey, chargeBoxId), exception);
            }

            var error = callback.getErrorResponsesByChargeBoxId().get(chargeBoxId);
            if (error != null) {
                throw new SteveException("%s station '%s' returned CallError for ChangeConfiguration key '%s': %s".formatted(prefix, chargeBoxId, configKey, error));
            }

            var status = callback.getSuccessResponsesByChargeBoxId().get(chargeBoxId);
            if (status == null) {
                throw new SteveException("%s missing ChangeConfiguration response for key '%s' from station '%s'".formatted(prefix, configKey, chargeBoxId));
            }

            if (status == ConfigurationStatus.REBOOT_REQUIRED) {
                log.warn("Station '{}' changed the key '{}', but needs a reboot for it to take effect", chargeBoxId, configKey);
                return;
            }

            if (status != ConfigurationStatus.ACCEPTED) {
                throw new SteveException("%s station '%s' rejected ChangeConfiguration key '%s' with status '%s'".formatted(prefix, chargeBoxId, configKey, status.value()));
            }
        } catch (SteveException.BadRequest e) {
            log.warn("{} skipping ChangeConfiguration for key={} at offline/unreachable station={}", prefix, configKey, chargeBoxId);
        } catch (SteveException e) {
            throw e;
        } catch (Exception e) {
            throw new SteveException("%s failed to apply ChangeConfiguration for key '%s' at station '%s'".formatted(prefix, configKey, chargeBoxId), e);
        }
    }
}
