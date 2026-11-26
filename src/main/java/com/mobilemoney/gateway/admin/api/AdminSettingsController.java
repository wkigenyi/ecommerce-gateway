package com.mobilemoney.gateway.admin.api;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mobilemoney.gateway.common.error.ApiException;
import com.mobilemoney.gateway.settings.EnvironmentSettings;
import com.mobilemoney.gateway.settings.PlatformSetting;
import com.mobilemoney.gateway.settings.PlatformSettings;

/**
 * Platform settings in the console. The few that admins may change ({@link PlatformSetting}) take effect at once,
 * without a restart; the rest are shown read-only, secrets only as set or not set. Also served to the web UI
 * under {@code /api/ui/admin/settings}.
 */
@RestController
@RequestMapping({"/api/admin/settings", "/api/ui/admin/settings"})
class AdminSettingsController {

    /**
     * @param value              in force now: {@code unit} says whether shillings, a count, seconds or per minute
     * @param environmentDefault what applies without an override (from the environment variable {@code envVar})
     * @param overridden         an admin's value is in force; {@code updatedAt} / {@code updatedBy} say whose
     */
    record SettingResponse(String key, PlatformSetting.Group group, PlatformSetting.Unit unit, String description,
                           long value, long environmentDefault, boolean overridden, String envVar, long min,
                           long max, Instant updatedAt, String updatedBy) {

        static SettingResponse of(PlatformSettings.Effective e) {
            PlatformSetting s = e.setting();
            PlatformSettings.Override o = e.override();
            return new SettingResponse(s.key(), s.group(), s.unit(), s.description(), e.value(),
                    e.environmentDefault(), o != null, s.envVar(), s.min(), s.max(),
                    o == null ? null : o.updatedAt(), o == null ? null : o.updatedBy());
        }
    }

    record SettingsResponse(List<SettingResponse> settings, List<EnvironmentSettings.Entry> environment) {}

    record SetRequest(@NotNull Long value) {}

    /** {@code oldValue} / {@code newValue} null: the environment default, which was {@code defaultValue}. */
    record ChangeResponse(UUID id, String key, Long oldValue, Long newValue, long defaultValue, String changedBy,
                          Instant changedAt) {

        static ChangeResponse of(PlatformSettings.Change c) {
            return new ChangeResponse(c.id(), c.key(), c.oldValue(), c.newValue(), c.defaultValue(), c.changedBy(),
                    c.changedAt());
        }
    }

    private final PlatformSettings settings;
    private final EnvironmentSettings environment;

    AdminSettingsController(PlatformSettings settings, EnvironmentSettings environment) {
        this.settings = settings;
        this.environment = environment;
    }

    @GetMapping
    SettingsResponse all() {
        return new SettingsResponse(settings.all().stream().map(SettingResponse::of).toList(), environment.all());
    }

    @PutMapping("/{key}")
    SettingResponse set(@PathVariable String key, @Valid @RequestBody SetRequest req, Principal who) {
        return SettingResponse.of(settings.set(setting(key), req.value(), who.getName()));
    }

    /** Back to the environment default. */
    @DeleteMapping("/{key}")
    SettingResponse reset(@PathVariable String key, Principal who) {
        return SettingResponse.of(settings.reset(setting(key), who.getName()));
    }

    /** Newest first; {@code key} narrows it to one setting. */
    @GetMapping("/changes")
    List<ChangeResponse> changes(@RequestParam(required = false) String key,
                                 @RequestParam(defaultValue = "100") int limit) {
        PlatformSetting setting = key == null || key.isBlank() ? null : setting(key);
        return settings.changes(setting, Math.clamp(limit, 1, 500)).stream().map(ChangeResponse::of).toList();
    }

    private static PlatformSetting setting(String key) {
        return PlatformSetting.byKey(key).orElseThrow(() -> ApiException.notFound("Setting"));
    }
}
