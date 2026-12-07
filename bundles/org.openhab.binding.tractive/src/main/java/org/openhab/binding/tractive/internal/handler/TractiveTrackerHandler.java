/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.tractive.internal.handler;

import static org.openhab.binding.tractive.internal.TractiveBindingConstants.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.jetty.client.ContentResponse;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.StringRequestContent;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.HttpStatus;
import org.openhab.binding.tractive.internal.TractiveStateDescriptionProvider;
import org.openhab.binding.tractive.internal.channel.TractiveEventListener;
import org.openhab.binding.tractive.internal.config.TractiveTrackerConfiguration;
import org.openhab.binding.tractive.internal.util.PollGuard;
import org.openhab.binding.tractive.internal.util.SharedRateLimitBucket;
import org.openhab.binding.tractive.internal.util.TractiveRetryUtil;
import org.openhab.binding.tractive.internal.util.TractiveTaskTracker;
import org.openhab.core.library.types.DateTimeType;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PointType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.SIUnits;
import org.openhab.core.library.unit.Units;
import org.openhab.core.thing.Bridge;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.types.UnDefType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/**
 * Abstract base class for all Tractive tracker thing handlers. Provides shared
 * authentication, REST polling, channel event handling, and state-update
 * helpers. Concrete subclasses implement the model-specific {@link #handleCommand}
 * and {@link #applyHealthOverview} behaviour.
 *
 * @author Erik De Boeck - Initial contribution
 */
@NonNullByDefault
public abstract class TractiveTrackerHandler extends BaseThingHandler implements TractiveEventListener {

    protected final Logger logger = LoggerFactory.getLogger(getClass());

    protected final Gson gson = new Gson();
    protected final TractiveTaskTracker taskTracker = new TractiveTaskTracker();
    protected String trackerId = "";
    protected String trackedPetId = "";

    private static final long DEFAULT_MIN_POLL_INTERVAL_MS = 10_000;
    private static final long LAST_CONTACT_MIN_UPDATE_INTERVAL_MS = 5_000;

    private final PollGuard<JsonObject> trackerDetailsGuard = new PollGuard<>(DEFAULT_MIN_POLL_INTERVAL_MS);
    private final PollGuard<JsonObject> hwReportGuard = new PollGuard<>(DEFAULT_MIN_POLL_INTERVAL_MS);
    private final PollGuard<JsonObject> positionReportGuard = new PollGuard<>(DEFAULT_MIN_POLL_INTERVAL_MS);
    /**
     * Shares {@code guardIntervalMs} with the three {@code graph.tractive.com}-backed guards above in
     * {@link #initialize()}, but, unlike them, is never plugged into {@link #tryConsumeSharedBudget}:
     * {@link #pollHealthOverview(TractiveAccountHandler)} hits {@code aps-api.tractive.com}, a separate host with its
     * own separate rate-limit budget that {@link SharedRateLimitBucket} deliberately doesn't model. Measurements in
     * {@code doc/rate-limit-probes/README.md} suggest that host may be limited by concurrent in-flight requests rather
     * than sustained rate, unlike {@code graph.tractive.com}'s token-bucket behavior -- clean at every sequential
     * spacing tested (including roughly 10 calls/second sustained), but failing once requests became simultaneous.
     * Since this guard's own {@code IN_PROGRESS} check already prevents more than one in-flight request to this
     * endpoint at a time, sharing the poll interval with the other three guards is believed low-risk even without a
     * bucket of its own -- but that's a read of limited evidence, not a confirmed mechanism, and this host has no
     * {@link SharedRateLimitBucket} equivalent to fall back on if the read turns out wrong.
     */
    private final PollGuard<JsonObject> healthOverviewGuard = new PollGuard<>(DEFAULT_MIN_POLL_INTERVAL_MS);
    /**
     * Deliberately not re-tuned to {@code config.refreshInterval} in {@link #initialize()}, unlike its four siblings
     * above. {@link #pollProfile(TractiveAccountHandler)} is off the periodic poll schedule entirely: profile data
     * barely changes, so it's only fetched once at startup, via the {@code refreshProfile()} action, or on a
     * {@code REFRESH} command. Stays pinned to {@link #DEFAULT_MIN_POLL_INTERVAL_MS} unconditionally.
     */
    private final PollGuard<JsonObject> profileGuard = new PollGuard<>(DEFAULT_MIN_POLL_INTERVAL_MS);

    private volatile boolean powerSaving = false;
    private volatile boolean subscriptionInactive;
    private final Map<String, ScheduledFuture<?>> autoOffTasks = new ConcurrentHashMap<>();
    private volatile boolean recurringPollEnabled;
    private volatile @Nullable Long lastAppliedPositionTime;
    private volatile @Nullable Long lastAppliedHwTime;
    private volatile @Nullable Instant lastAppliedHealthSyncedAt;
    private volatile boolean positionGroupLinked;
    private volatile boolean healthOverviewLinked;
    private volatile long lastContactUpdateMs;

    private static final String[] POSITION_GROUP_CHANNEL_IDS = { CHANNEL_LOCATION, CHANNEL_LAST_POSITION_TIME,
            CHANNEL_SPEED, CHANNEL_SENSOR_USED, CHANNEL_POSITION_ACCURACY, CHANNEL_NEARBY_USER_ID,
            CHANNEL_POSITION_STATUS };

    protected final TractiveStateDescriptionProvider stateDescriptionProvider;

    /**
     * Creates a new tracker handler for the given thing.
     */
    protected TractiveTrackerHandler(Thing thing, TractiveStateDescriptionProvider stateDescriptionProvider) {
        super(thing);
        this.stateDescriptionProvider = stateDescriptionProvider;
    }

    @Override
    public Set<String> getTargetIds() {
        return Set.of(trackerId, trackedPetId);
    }

    @Override
    public void onChannelEvent(String messageType, JsonObject event) {
        logger.trace("Channel event: messageType={}", messageType);
        switch (messageType) {
            case MESSAGE_TRACKER_STATUS:
                applyTrackerStateReason(event);
                applyControlState(CHANNEL_LED, event, COMMAND_LED_CONTROL);
                applyControlState(CHANNEL_BUZZER, event, COMMAND_BUZZER_CONTROL);
                updateControlTiming(CHANNEL_LED_TIMEOUT, CHANNEL_LED_REMAINING, event, COMMAND_LED_CONTROL);
                updateControlTiming(CHANNEL_BUZZER_TIMEOUT, CHANNEL_BUZZER_REMAINING, event, COMMAND_BUZZER_CONTROL);
                updateControlDiagnostics(CHANNEL_LED_PENDING, CHANNEL_LED_RECONNECTING, CHANNEL_LED_STARTED_AT, event,
                        COMMAND_LED_CONTROL);
                updateControlDiagnostics(CHANNEL_BUZZER_PENDING, CHANNEL_BUZZER_RECONNECTING, CHANNEL_BUZZER_STARTED_AT,
                        event, COMMAND_BUZZER_CONTROL);
                scheduleOrCancelAutoOff(CHANNEL_BUZZER, CHANNEL_BUZZER_REMAINING, event, COMMAND_BUZZER_CONTROL);
                scheduleOrCancelAutoOff(CHANNEL_LED, CHANNEL_LED_REMAINING, event, COMMAND_LED_CONTROL);
                applyControlState(CHANNEL_LIVE_TRACKING, event, COMMAND_LIVE_TRACKING);
                updateControlTiming(CHANNEL_LIVE_TRACKING_TIMEOUT, CHANNEL_LIVE_TRACKING_REMAINING, event,
                        COMMAND_LIVE_TRACKING);
                updateControlDiagnostics(CHANNEL_LIVE_TRACKING_PENDING, CHANNEL_LIVE_TRACKING_RECONNECTING,
                        CHANNEL_LIVE_TRACKING_STARTED_AT, event, COMMAND_LIVE_TRACKING);
                scheduleOrCancelAutoOff(CHANNEL_LIVE_TRACKING, CHANNEL_LIVE_TRACKING_REMAINING, event,
                        COMMAND_LIVE_TRACKING);
                updateStringChannel(CHANNEL_TRACKER_STATE, event, FIELD_TRACKER_STATE_LIVE, true);
                updateStringChannel(CHANNEL_CHARGING_STATE, event, FIELD_CHARGING_STATE, true);
                updateStringChannel(CHANNEL_BATTERY_STATE, event, FIELD_BATTERY_STATE, true);
                applyPowerSavingZoneId(event);
                applyPrioritizedZone(event);
                if (event.has(FIELD_POSITION) && event.get(FIELD_POSITION).isJsonObject()) {
                    applyPositionReport(event.get(FIELD_POSITION).getAsJsonObject());
                    Long positionTime = lastAppliedPositionTime;
                    if (isLinked(CHANNEL_ZONE_LAST_SEEN_AT) && positionTime != null && event.has(FIELD_PRIORITIZED_ZONE)
                            && event.get(FIELD_PRIORITIZED_ZONE).isJsonObject()) {
                        updateState(CHANNEL_ZONE_LAST_SEEN_AT,
                                new DateTimeType(Instant.ofEpochSecond(positionTime).atZone(ZoneId.systemDefault())));
                    }
                }
                if (event.has(FIELD_HARDWARE) && event.get(FIELD_HARDWARE).isJsonObject()) {
                    applyHwReport(event.get(FIELD_HARDWARE).getAsJsonObject());
                }
                break;
            case MESSAGE_HEALTH_OVERVIEW:
                if (event.has(FIELD_CONTENT) && event.get(FIELD_CONTENT).isJsonObject()) {
                    applyHealthOverviewIfNewer(event.get(FIELD_CONTENT).getAsJsonObject());
                }
                break;
            case MESSAGE_START_FAILED:
                applyStartFailed(event);
                break;
            case MESSAGE_COMMAND_CONFIRMED:
            case MESSAGE_ACTIVITY_DATA_UPDATED:
                logger.trace("Ignoring known no-op channel event message={}", messageType);
                break;
            default:
                logger.debug("Ignoring unrecognized channel event message={}", messageType);
                break;
        }
        bumpLastContact();
        updateStatus(ThingStatus.ONLINE);
    }

    @Override
    public void initialize() {
        TractiveTrackerConfiguration config = getConfigAs(TractiveTrackerConfiguration.class);
        trackerId = config.trackerId.trim().toUpperCase(Locale.ROOT);
        trackedPetId = config.trackedPetId.trim();

        long guardIntervalMs = config.refreshInterval > 0 ? config.refreshInterval * 1000L
                : DEFAULT_MIN_POLL_INTERVAL_MS;
        recurringPollEnabled = config.refreshInterval > 0;
        trackerDetailsGuard.setMinIntervalMs(guardIntervalMs);
        hwReportGuard.setMinIntervalMs(guardIntervalMs);
        positionReportGuard.setMinIntervalMs(guardIntervalMs);
        healthOverviewGuard.setMinIntervalMs(guardIntervalMs);

        positionGroupLinked = isAnyPositionChannelLinked();
        healthOverviewLinked = isAnyHealthOverviewChannelLinked();

        if (trackerId.isBlank()) {
            updateStatus(ThingStatusDetail.CONFIGURATION_ERROR, "Tracker ID must be configured");
            return;
        }
        if (trackedPetId.isBlank()) {
            updateStatus(ThingStatusDetail.CONFIGURATION_ERROR, "Pet/trackable ID must be configured");
            return;
        }

        updateStatus(ThingStatus.UNKNOWN);

        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge == null) {
            updateStatus(ThingStatusDetail.BRIDGE_UNINITIALIZED, "No bridge configured");
            return;
        }
        bridge.registerListener(this);

        taskTracker.track(scheduler.schedule(() -> {
            try {
                if (bridge.getAccessToken() != null) {
                    pollAll();
                    pollProfile(bridge);
                    updateStatus(ThingStatus.ONLINE);
                }
                if (config.refreshInterval > 0) {
                    taskTracker.track(scheduler.scheduleWithFixedDelay(this::pollAll, config.refreshInterval,
                            config.refreshInterval, TimeUnit.SECONDS));
                }
            } catch (RuntimeException e) {
                updateStatus(ThingStatusDetail.COMMUNICATION_ERROR,
                        "Unexpected error during initialization: " + e.getMessage());
            }
        }, 0, TimeUnit.SECONDS));
    }

    @Override
    public void bridgeStatusChanged(ThingStatusInfo bridgeStatusInfo) {
        if (bridgeStatusInfo.getStatus() == ThingStatus.ONLINE) {
            updateStatus(ThingStatus.UNKNOWN);
            TractiveAccountHandler bridge = getAccountHandler();
            taskTracker.track(scheduler.schedule(() -> {
                try {
                    pollAll();
                    if (bridge != null && profileGuard.getCached() == null) {
                        pollProfile(bridge);
                    }
                    updateStatus(ThingStatus.ONLINE);
                } catch (RuntimeException e) {
                    updateStatus(ThingStatusDetail.COMMUNICATION_ERROR,
                            "Unexpected error during refresh: " + e.getMessage());
                }
            }, 0, TimeUnit.SECONDS));
        } else {
            updateStatus(ThingStatusDetail.BRIDGE_OFFLINE);
        }
    }

    @Override
    public void dispose() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge != null) {
            bridge.unregisterListener(this);
        }
        taskTracker.cancelAll();
        super.dispose();
    }

    /**
     * Maintains {@link #positionGroupLinked}/{@link #healthOverviewLinked}: unlike {@link #isLinked}, a per-channel
     * check on the framework's link registry, these are cached so {@link #pollPositionReport}/{@link
     * #pollHealthOverview} can skip their entire REST call and what follows on the recurring poll without a registry
     * lookup on every tick. {@link #channelLinked} always fires for every pre-existing link when the handler
     * initializes, as well as for every later new link, so the cache always starts correct and stays correct without a
     * separate startup sweep. The flag is set <b>before</b> calling {@code super.channelLinked()}, not after. Setting
     * the flag afterward would leave a race where that very poll could still read the pre-link value.
     */
    @Override
    public void channelLinked(ChannelUID channelUID) {
        if (containsChannel(POSITION_GROUP_CHANNEL_IDS, channelUID)) {
            positionGroupLinked = true;
        } else if (containsChannel(getHealthOverviewChannelIds(), channelUID)) {
            healthOverviewLinked = true;
        }
        super.channelLinked(channelUID);
    }

    /**
     * See {@link #channelLinked}. Losing one link doesn't mean every channel {@link #pollPositionReport}/{@link
     * #pollHealthOverview} could write should stop being polled -- rechecks whether any other one is still linked.
     * This {@link #isLinked} recheck only ever runs in response to a real unlink event, not on every poll tick.
     */
    @Override
    public void channelUnlinked(ChannelUID channelUID) {
        super.channelUnlinked(channelUID);
        if (containsChannel(POSITION_GROUP_CHANNEL_IDS, channelUID)) {
            positionGroupLinked = isAnyPositionChannelLinked();
        } else if (containsChannel(getHealthOverviewChannelIds(), channelUID)) {
            healthOverviewLinked = isAnyHealthOverviewChannelLinked();
        }
    }

    /**
     * Whether {@code channelUID} is one of the given channel IDs. Used by {@link #channelLinked}/{@link
     * #channelUnlinked} to tell which cached flag a just-(un)linked channel affects, by checking membership in the
     * same per-model channel-ID list {@link #isAnyPositionChannelLinked}/{@link #isAnyHealthOverviewChannelLinked}
     * already poll against -- not any notion of openHAB channel *group* names. That distinction matters: {@link
     * #getHealthOverviewChannelIds} is deliberately named after the {@code health_overview} payload it comes from,
     * not after a channel group, since (for the Dog 6) its channels actually span two real groups -- most from
     * {@code health}, but {@code bark} from the separate {@code dog} group -- so a name like "health group channel
     * IDs" would misdescribe its own contents.
     */
    private static boolean containsChannel(String[] channelIds, ChannelUID channelUID) {
        String id = channelUID.getId();
        for (String channelId : channelIds) {
            if (channelId.equals(id)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAnyPositionChannelLinked() {
        return isAnyChannelLinked(POSITION_GROUP_CHANNEL_IDS);
    }

    /**
     * Whether any channel populated by {@link #applyHealthOverview} is linked -- skips the whole REST call when
     * nothing is, mirroring the same-purpose checks for the other poll methods. The channel set itself comes from
     * the abstract {@link #getHealthOverviewChannelIds}, for the same reason {@link #applyHealthOverview} is
     * abstract: it differs from tracker type to tracker type. The linking check itself doesn't differ between
     * models, so unlike {@code applyHealthOverview}, only the data is abstracted here, not the behavior.
     */
    private boolean isAnyHealthOverviewChannelLinked() {
        return isAnyChannelLinked(getHealthOverviewChannelIds());
    }

    /**
     * Returns {@code true} if any of the given channel IDs currently has an Item linked to it.
     */
    private boolean isAnyChannelLinked(String[] channelIds) {
        for (String channelId : channelIds) {
            if (isLinked(channelId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The channel IDs {@link #applyHealthOverview} populates, backing {@link #isAnyHealthOverviewChannelLinked} and,
     * via {@link #containsChannel}, {@link #channelLinked}/{@link #channelUnlinked}. Abstract for the same reason
     * {@link #applyHealthOverview} is: the actual channel set -- and which openHAB channel-group ID(s) it spans --
     * differs from tracker type to tracker type, and this base class no longer needs to know that shape at all.
     * Deliberately named after the {@code health_overview} data source, not a channel group: for the Dog 6 the
     * returned set spans both the {@code health} group and (for {@code bark}) the separate {@code dog} group, so a
     * "group" name would misdescribe it.
     */
    protected abstract String[] getHealthOverviewChannelIds();

    /**
     * Returns the parent bridge cast to {@link TractiveAccountHandler}, or {@code null} if the
     * bridge is absent or of an unexpected type.
     */
    protected @Nullable TractiveAccountHandler getAccountHandler() {
        Bridge bridge = getBridge();
        if (bridge != null && bridge.getHandler() instanceof TractiveAccountHandler handler) {
            return handler;
        }
        return null;
    }

    /**
     * Performs an authenticated GET and returns the parsed JSON body, or {@code null} on any HTTP or parse error.
     * Retries automatically on HTTP 429.
     *
     * @param sharedBucket the {@link SharedRateLimitBucket} for this call's host, or {@code null} if it has none;
     *            forwarded so a HTTP 429 can correct that bucket's local estimate
     */
    protected @Nullable JsonObject getJson(TractiveAccountHandler bridge, String url,
            @Nullable SharedRateLimitBucket sharedBucket) {
        ContentResponse response = executeGet(bridge, url, sharedBucket);
        if (response == null) {
            return null;
        }
        return gson.fromJson(response.getContentAsString(), JsonObject.class);
    }

    /**
     * Sends a tracker command. Tractive commands use GET, not POST.
     *
     * Failures are logged at WARN and silently swallowed; commands are best-effort.
     *
     * Consumes a token from the shared {@code graph.tractive.com} rate-limit bucket if one is available, purely to keep
     * its internal accounting honest about traffic -- the request itself is always sent regardless of the result,
     * since commands are best-effort and shouldn't be silently dropped by the binding's bookkeeping.
     * Whether a subsequent HTTP 429 corrects the shared bucket depends on the result, though: it's only passed
     * downstream (instead of {@code null}) when this call's own token was actually available, so HTTP 429 reaching
     * {@link TractiveRetryUtil} always genuinely contradicts what the local model believed.
     */
    protected void sendCommand(HttpClient httpClient, TractiveAccountHandler bridge, String commandName, String state) {
        SharedRateLimitBucket graphBucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailable = graphBucket.tryConsume();
        String url = API_BASE_URL + "tracker/" + trackerId + "/command/" + commandName + "/" + state;
        ContentResponse response = sendGetWithReauth(bridge, httpClient, url, "Command " + commandName + "/" + state,
                tokenWasAvailable ? graphBucket : null);
        if (response == null) {
            logger.warn("Command {}/{} could not be completed", commandName, state);
            return;
        }
        if (response.getStatus() != HttpStatus.OK_200) {
            logger.warn("Command {}/{} returned HTTP {}", commandName, state, response.getStatus());
        } else {
            logger.trace("Command {}/{} → {}", commandName, state, response.getContentAsString());
            bumpLastContact();
        }
    }

    /**
     * Sets the tracker's battery-save mode. Unlike the buzzer/LED/live-tracking commands this is a cloud-side
     * account setting, sent as {@code POST tracker/{trackerId}/battery_save_mode} with body
     * {@code {"battery_save_mode": <bool>}}, and it is accepted regardless of tracker dormancy. The HTTP response
     * is the full {@code tracker/{trackerId}} object, so the channel is updated to the confirmed value straight
     * from it. Consumes a shared {@code graph.tractive.com} rate-limit token, same as {@link #sendCommand}.
     */
    protected void setBatterySaveMode(HttpClient httpClient, TractiveAccountHandler bridge, boolean on) {
        SharedRateLimitBucket graphBucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailable = graphBucket.tryConsume();
        JsonObject body = new JsonObject();
        body.addProperty(FIELD_BATTERY_SAVE_MODE, on);
        String url = API_BASE_URL + "tracker/" + trackerId + "/" + FIELD_BATTERY_SAVE_MODE;
        ContentResponse response = sendWithReauth(bridge, httpClient, url, HttpMethod.POST, gson.toJson(body),
                "Set battery-save mode " + on, tokenWasAvailable ? graphBucket : null);
        if (response == null) {
            logger.warn("Set battery-save mode {} could not be completed", on);
            return;
        }
        if (response.getStatus() != HttpStatus.OK_200) {
            logger.warn("Set battery-save mode {} returned HTTP {}: {}", on, response.getStatus(),
                    response.getContentAsString());
            return;
        }
        logger.trace("Set battery-save mode {} → {}", on, response.getContentAsString());
        bumpLastContact();
        JsonObject json = gson.fromJson(response.getContentAsString(), JsonObject.class);
        if (json != null) {
            applyBatterySaveMode(json);
        }
    }

    /**
     * Sets the tracker's live-tracking duration: {@code PUT tracker/{trackerId}/lt_timeout} with body
     * {@code {"timeout": <seconds>}}. Only the tracker's owner account may do this -- Tractive rejects a shared
     * account with HTTP 403 / code 8006. Like {@link #setPetDetailField}, this checks the {@code trackerReadOnly}
     * property first and sends nothing for a read-only account: the channel is also marked read-only per account via
     * {@link TractiveStateDescriptionProvider} (see {@link #applyTrackerDetails}), but that is only a UI hint which
     * openHAB core does not enforce when it dispatches a command. The HTTP response is the full
     * {@code tracker/{trackerId}} object, so the channel is updated to the confirmed value straight from it.
     * Consumes a shared {@code graph.tractive.com} rate-limit token, same as {@link #setBatterySaveMode}.
     */
    protected void setLiveTrackingDuration(HttpClient httpClient, TractiveAccountHandler bridge,
            QuantityType<?> seconds) {
        if ("true".equalsIgnoreCase(thing.getProperties().get(PROPERTY_TRACKER_READ_ONLY))) {
            logger.warn("Not writing {}: this account only has shared/read-only access to this tracker",
                    CHANNEL_LIVE_TRACKING_DURATION);
            return;
        }
        long timeoutSeconds = Math.round(seconds.doubleValue());
        SharedRateLimitBucket graphBucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailable = graphBucket.tryConsume();
        JsonObject body = new JsonObject();
        body.addProperty(FIELD_TIMEOUT, timeoutSeconds);
        String url = API_BASE_URL + "tracker/" + trackerId + "/" + LT_TIMEOUT_PATH;
        ContentResponse response = sendWithReauth(bridge, httpClient, url, HttpMethod.PUT, gson.toJson(body),
                "Set live-tracking duration " + timeoutSeconds, tokenWasAvailable ? graphBucket : null);
        if (response == null) {
            logger.warn("Set live-tracking duration {} could not be completed", timeoutSeconds);
            return;
        }
        if (response.getStatus() != HttpStatus.OK_200) {
            logger.warn("Set live-tracking duration {} returned HTTP {}: {}", timeoutSeconds, response.getStatus(),
                    response.getContentAsString());
            return;
        }
        logger.trace("Set live-tracking duration {} → {}", timeoutSeconds, response.getContentAsString());
        bumpLastContact();
        JsonObject json = gson.fromJson(response.getContentAsString(), JsonObject.class);
        if (json != null) {
            applyLiveTrackingDuration(json);
        }
    }

    /**
     * Starts or stops a separation-anxiety monitoring phase for the tracked pet: an empty-body
     * {@code PUT pet/{petId}/separation/phase/start|stop} on the {@code aps-api.tractive.com} health host -- a
     * different host from the buzzer/LED/live-tracking commands and from {@link #sendCommand}, so no
     * {@code graph.tractive.com} rate-limit token is consumed. Success is HTTP 204 (any 2xx). The confirmed state
     * arrives via the {@code health_overview} push/poll's {@code separationPhaseStatus.isPhaseOngoing}, usually
     * within a few seconds; until then the channel shows openHAB's optimistic echo.
     */
    protected void setSeparationPhase(HttpClient httpClient, TractiveAccountHandler bridge, boolean start) {
        String action = start ? SEPARATION_PHASE_START : SEPARATION_PHASE_STOP;
        String url = APS_BASE_URL + "pet/" + trackedPetId + "/separation/phase/" + action;
        ContentResponse response = sendWithReauth(bridge, httpClient, url, HttpMethod.PUT, null,
                "Separation phase " + action, null);
        if (response == null) {
            logger.warn("Separation phase {} could not be completed", action);
            return;
        }
        int status = response.getStatus();
        if (status < HttpStatus.OK_200 || status >= HttpStatus.MULTIPLE_CHOICES_300) {
            logger.warn("Separation phase {} returned HTTP {}: {}", action, status, response.getContentAsString());
            return;
        }
        logger.trace("Separation phase {} → HTTP {}", action, status);
        bumpLastContact();
    }

    /**
     * Sets the pet's height. Commanded value must already be a valid {@code QuantityType} convertible to metres
     * -- {@link org.openhab.binding.tractive.internal.handler.TractiveDog6Handler#handleCommand} does that
     * conversion before calling this, so a failed conversion never reaches here.
     */
    protected void setHeight(HttpClient httpClient, TractiveAccountHandler bridge, QuantityType<?> metres) {
        setPetDetailField(httpClient, bridge, FIELD_HEIGHT, metres, CHANNEL_HEIGHT);
    }

    /**
     * Sets the pet's weight. Commanded value must already be a valid {@code QuantityType} convertible to grams --
     * see {@link #setHeight} for why the conversion happens before this is called, not inside it.
     */
    protected void setWeight(HttpClient httpClient, TractiveAccountHandler bridge, QuantityType<?> grams) {
        setPetDetailField(httpClient, bridge, FIELD_WEIGHT, grams, CHANNEL_WEIGHT);
    }

    /**
     * Writes a single {@code pet_detail} field. Checks the account's own {@code petReadOnly} property first: the
     * matching channel is also marked read-only per-account via {@link TractiveStateDescriptionProvider} (see
     * {@link #applyProfile}), but that state-description flag is a UI hint only -- openHAB core does not enforce
     * it when dispatching a command, so a rule, the REST API, or a stale UI page could still reach this method.
     * This property check is the actual gate, failing fast with no HTTP call instead of letting the request go
     * out and bounce off Tractive's own account-ownership check.
     *
     * Otherwise fetches a fresh {@code trackable_object/{trackedPetId}} (needed for both the {@code pet_detail}
     * resource's own id -- distinct from {@code trackedPetId} -- and a fresh {@code _version}, required and
     * enforced by the server), then {@code PUT pet_detail/{id}} with all eleven {@link #PET_DETAIL_WRITE_FIELDS}
     * copied verbatim from that fresh read except the one field actually changing. Sends the full body rather
     * than a minimal one containing only the changed field: omitting a field has been observed to leave it
     * unchanged rather than nulling it, but Tractive's API is undocumented and unversioned, so that behaviour
     * might change. The read-then-write already needs the fresh {@code _version} from the same GET regardless,
     * so sending the other ten fields back unchanged costs nothing extra. Both HTTP calls draw on
     * {@link TractiveAccountHandler#getGraphApiRateLimitBucket()}; {@code trackable_object}/{@code pet_detail}
     * share that same account-wide bucket with {@code tracker}/{@code device_hw_report}/{@code device_pos_report}.
     * A stale {@code _version} (someone else changed the pet's profile in between) surfaces as a plain WARN with
     * the server's own HTTP 400/code 7002 body -- deliberately not auto-retried, a rare race on a single-account
     * resource. On success, the channel is updated directly to the commanded value without a follow-up read: the
     * PUT response body is minimal ({@code _id}/{@code _type}/{@code _version} only) and never carries the
     * field's new value, so there is nothing worth parsing out of it. The {@code 200} status alone is trusted as
     * sufficient -- the one real failure mode, a stale {@code _version}, already surfaces loudly as its own
     * {@code 400}/{@code 7002} above rather than silently applying the wrong value.
     */
    private void setPetDetailField(HttpClient httpClient, TractiveAccountHandler bridge, String fieldName,
            QuantityType<?> value, String channelId) {
        if ("true".equalsIgnoreCase(thing.getProperties().get(PROPERTY_PET_READ_ONLY))) {
            logger.warn("Not writing {}: this account only has shared/read-only access to this pet", channelId);
            return;
        }

        SharedRateLimitBucket graphBucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailableForGet = graphBucket.tryConsume();
        JsonObject profile = getJson(bridge, API_BASE_URL + "trackable_object/" + trackedPetId,
                tokenWasAvailableForGet ? graphBucket : null);
        JsonObject details = (profile != null && profile.has(FIELD_DETAILS)
                && profile.get(FIELD_DETAILS).isJsonObject()) ? profile.get(FIELD_DETAILS).getAsJsonObject() : null;
        if (details == null || !details.has(FIELD_ID) || !details.has(FIELD_VERSION)) {
            logger.warn("Could not fetch a fresh pet_detail id/_version -- {} not written", channelId);
            return;
        }

        JsonObject body = new JsonObject();
        for (String key : PET_DETAIL_WRITE_FIELDS) {
            if (details.has(key)) {
                body.add(key, details.get(key));
            }
        }
        body.addProperty(fieldName, value.doubleValue());
        body.addProperty(FIELD_VERSION, details.get(FIELD_VERSION).getAsString());

        String petDetailId = details.get(FIELD_ID).getAsString();
        boolean tokenWasAvailableForPut = graphBucket.tryConsume();
        ContentResponse response = sendWithReauth(bridge, httpClient, API_BASE_URL + "pet_detail/" + petDetailId,
                HttpMethod.PUT, gson.toJson(body), "Set " + channelId, tokenWasAvailableForPut ? graphBucket : null);
        if (response == null) {
            logger.warn("Set {} could not be completed", channelId);
            return;
        }
        if (response.getStatus() != HttpStatus.OK_200) {
            logger.warn("Set {} returned HTTP {}: {}", channelId, response.getStatus(), response.getContentAsString());
            return;
        }
        bumpLastContact();
        updateState(channelId, value);
    }

    /**
     * Triggers an immediate health overview refresh outside the polling schedule.
     * Intended to be called from the tracker model's {@code ThingActions} implementation (e.g.
     * {@link org.openhab.binding.tractive.internal.action.TractiveDog6Actions} for the Dog 6).
     */
    public void refreshHealthOverview() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge != null) {
            pollHealthOverview(bridge);
        }
    }

    /**
     * Triggers an immediate Device Info and battery-level refresh outside the polling schedule. This also calls
     * {@link #pollTrackerDetails}, but Tracker Status won't actually change as a result unless this happens to be
     * the very first successful call ever: REST only ever seeds that group once (see {@link #applyTrackerDetails}),
     * since a manually-triggered REST response is no more trustworthy at telling whether it's fresher than the
     * real-time channel's own state than an unattended one is.
     *
     * Intended to be called from the tracker model's {@code ThingActions} implementation (e.g.
     * {@link org.openhab.binding.tractive.internal.action.TractiveDog6Actions} for the Dog 6).
     */
    public void refreshHardware() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge != null) {
            pollTrackerDetails(bridge);
        }
    }

    /**
     * Fetches historical positions for this tracker between two instants.
     *
     * Consumes a token from the shared {@code graph.tractive.com} rate-limit bucket if one is available, purely to keep
     * its internal accounting honest about traffic -- the request itself is always sent regardless of the result.
     * Whether a subsequent HTTP 429 corrects the shared bucket depends on the result, though: it's only passed
     * downstream (instead of {@code null}) when this call's own token was actually available, so HTTP 429 reaching
     * {@link TractiveRetryUtil} always genuinely contradicts what the local model believed.
     *
     * @return the raw JSON array string, or {@code null} on any HTTP or parse error
     */
    public @Nullable String fetchPositions(ZonedDateTime from, ZonedDateTime to) {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge == null) {
            return null;
        }
        SharedRateLimitBucket graphBucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailable = graphBucket.tryConsume();
        String url = API_BASE_URL + "tracker/" + trackerId + "/positions?time_from=" + from.toEpochSecond()
                + "&time_to=" + to.toEpochSecond() + "&format=json";
        ContentResponse response = sendGetWithReauth(bridge, bridge.getHttpClient(), url, "fetchPositions",
                tokenWasAvailable ? graphBucket : null);
        if (response == null) {
            logger.warn("fetchPositions({}, {}) could not be completed", from, to);
            return null;
        }
        if (response.getStatus() != HttpStatus.OK_200) {
            logger.warn("fetchPositions({}, {}) returned HTTP {}", from, to, response.getStatus());
            return null;
        }
        bumpLastContact();
        return response.getContentAsString();
    }

    /**
     * Fetches the per-day activity and sleep rollups for this pet across a date window, from the
     * {@code aps-api.tractive.com} health service the native app uses for its history screens. Each upstream
     * endpoint returns one entry per calendar day for the whole window in a single call, so this is two HTTP
     * requests regardless of how wide the window is.
     *
     * The window is the local date of {@code from}/{@code to} in whatever zone the caller passed -- Tractive
     * keys this data by local calendar day, and the time-of-day components are ignored. Not
     * {@code PollGuard}-guarded and not on any schedule, same as {@link #fetchPositions}: an ad hoc,
     * deliberately-triggered call. {@code aps-api.tractive.com} is a separate host from the shared
     * {@code graph.tractive.com} rate-limit bucket and has only ever rate-limited on genuine concurrency, so
     * the two sequential requests here need no bucket.
     *
     * @return a JSON object string {@code {"activity": <body-or-null>, "sleep": <body-or-null>}}; a value is
     *         JSON {@code null} when that one call failed. Returns {@code null} only when there is no bridge or
     *         both calls failed.
     */
    public @Nullable String fetchHealthHistory(ZonedDateTime from, ZonedDateTime to) {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge == null) {
            return null;
        }
        String dateRange = "?dateFrom=" + from.toLocalDate() + "&dateTo=" + to.toLocalDate();
        String base = APS_BASE_URL + "pet/" + trackedPetId + "/";
        JsonObject activity = getJson(bridge, base + "activity/overview" + dateRange, null);
        JsonObject sleep = getJson(bridge, base + "sleep/overview" + dateRange, null);
        if (activity == null && sleep == null) {
            return null;
        }
        JsonObject combined = new JsonObject();
        combined.add("activity", activity != null ? activity : JsonNull.INSTANCE);
        combined.add("sleep", sleep != null ? sleep : JsonNull.INSTANCE);
        return combined.toString();
    }

    /**
     * Polls the REST endpoints that stay on the recurring schedule and updates the corresponding channels.
     * {@link #pollTrackerDetails} is included for {@code device-info#battery-save-mode} -- a mutable setting with
     * no real-time channel counterpart -- but skips its own HTTP call when nothing it could write is linked, and
     * the Tracker Status fields it also reads stay seed-once (see {@link #applyTrackerDetails}). The rest of
     * Device Info, and Profile, are still off this schedule -- see {@link #applyTrackerDetails} and
     * {@link #pollProfile}.
     *
     * While the bridge reports an explicit non-{@code ACTIVE} subscription ({@link #subscriptionInactive}), the
     * hardware, position and health polls are skipped. Polling resumes from {@link #onSubscriptionUpdate}.
     */
    protected void pollAll() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge == null || bridge.getThing().getStatus() != ThingStatus.ONLINE) {
            return;
        }
        pollTrackerDetails(bridge);
        if (subscriptionInactive) {
            logger.debug("Skipping hardware, position and health polls: subscription is not active");
            return;
        }
        pollHwReport(bridge);
        pollPositionReport(bridge);
        pollHealthOverview(bridge);
    }

    /**
     * Outcome of {@link #tryConsumeSharedBudget}: whether the caller should proceed with the HTTP call at all, and,
     * if so, which bucket (if any) to forward downstream to {@link #getJson}. {@code bucketForCall} is only the
     * real bucket when this call's own token was actually available -- when it proceeds anyway because
     * {@link #recurringPollEnabled} is {@code false}, it's {@code null}, so a subsequent HTTP 429 reaching
     * {@link TractiveRetryUtil} never logs its "believed available" WARN for a call already known to be a
     * bucket-bypassing exception, mirroring {@link #sendCommand}/{@code fetchPositions()}.
     */
    private record SharedBudgetResult(boolean proceed, @Nullable SharedRateLimitBucket bucketForCall) {
    }

    /**
     * Consumes one token from the bridge's shared {@code graph.tractive.com} rate-limit bucket (see
     * {@link SharedRateLimitBucket}). If none is available and {@link #recurringPollEnabled} is {@code true},
     * releases {@code guard} (so a later attempt isn't blocked by an in-progress/cooldown state for a call that
     * never happened) and re-applies its cached response, if any -- the same treatment as a
     * {@link PollGuard.AcquireResult#COOLDOWN} skip, just triggered by the shared account-level budget instead of
     * this endpoint's own interval. If {@link #recurringPollEnabled} is {@code false}, there is no future poll cycle
     * to retry a skipped call on, so the token is still consumed for accounting but the caller proceeds with the
     * HTTP call regardless -- the same "consume but never gate" treatment {@link #sendCommand} and
     * {@code fetchPositions()} already use for their own one-shot, deliberately-triggered calls.
     *
     * @return whether to proceed, and which bucket to forward if so -- see {@link SharedBudgetResult}
     */
    private SharedBudgetResult tryConsumeSharedBudget(TractiveAccountHandler bridge, PollGuard<JsonObject> guard,
            Consumer<JsonObject> applyCached, String logContext) {
        SharedRateLimitBucket bucket = bridge.getGraphApiRateLimitBucket();
        boolean tokenWasAvailable = bucket.tryConsume();
        if (tokenWasAvailable || !recurringPollEnabled) {
            return new SharedBudgetResult(true, tokenWasAvailable ? bucket : null);
        }
        guard.release();
        JsonObject cached = guard.getCached();
        if (cached != null) {
            logger.debug("{} skipped (shared rate-limit bucket empty): re-applying cached response", logContext);
            applyCached.accept(cached);
        } else {
            logger.debug("{} skipped (shared rate-limit bucket empty), no cached response to re-apply", logContext);
        }
        return new SharedBudgetResult(false, null);
    }

    /**
     * Polls tracker details and updates the hardware state channels. On {@link PollGuard.AcquireResult#COOLDOWN},
     * re-applies the cached response instead of doing nothing; on {@link PollGuard.AcquireResult#IN_PROGRESS}, a fresh
     * response is already in flight, so the cache is left untouched.
     */
    protected void pollTrackerDetails(TractiveAccountHandler bridge) {
        if (!isAnyTrackerDetailsChannelLinked() && trackerDetailsGuard.getCached() != null) {
            return;
        }
        PollGuard.AcquireResult result = trackerDetailsGuard.tryAcquire();
        if (result == PollGuard.AcquireResult.COOLDOWN) {
            JsonObject cached = trackerDetailsGuard.getCached();
            if (cached != null) {
                logger.debug("Tracker details poll skipped (cooldown, cached response is {} s old): re-applying",
                        trackerDetailsGuard.getCacheAgeMs() / 1000);
                applyTrackerDetails(cached);
            }
            return;
        }
        if (result == PollGuard.AcquireResult.IN_PROGRESS) {
            logger.trace("Skipping tracker details poll: already in progress");
            return;
        }
        SharedBudgetResult budget = tryConsumeSharedBudget(bridge, trackerDetailsGuard, this::applyTrackerDetails,
                "Tracker details poll");
        if (!budget.proceed()) {
            return;
        }
        try {
            JsonObject json = getJson(bridge, API_BASE_URL + "tracker/" + trackerId, budget.bucketForCall());
            if (json == null) {
                return;
            }
            applyTrackerDetails(json);
            trackerDetailsGuard.setCached(json);
        } finally {
            trackerDetailsGuard.release();
        }
    }

    /**
     * Applies a {@code tracker/{trackerId}} payload. The descriptive fields ({@code model_number},
     * {@code hw_edition}, {@code fw_version}, {@code geofence_sensitivity}) become Thing properties, not Channels
     * -- see {@link #applyDeviceInfoProperties}. {@code battery-save-mode} (via {@link #applyBatterySaveMode}) and
     * {@code live-tracking-duration} (via {@link #applyLiveTrackingDuration}) are mutable Channels written on every
     * call. The Tracker Status fields below are only ever written once, on the very first successful call -- checked
     * via {@link #trackerDetailsGuard}{@code .getCached()} being {@code null} rather than a dedicated field, since the
     * guard already distinguishes "never succeeded" from "succeeded at least once." That only works because the caller
     * applies before caching, so this check still sees the pre-this-call state.
     */
    private void applyTrackerDetails(JsonObject json) {
        applyDeviceInfoProperties(json);
        updatePowerSavingFlag(json, FIELD_STATE_REASON);
        applyBatterySaveMode(json);
        applyLiveTrackingDuration(json);
        boolean trackerReadOnly = json.has(FIELD_READ_ONLY) && !json.get(FIELD_READ_ONLY).isJsonNull()
                && json.get(FIELD_READ_ONLY).getAsBoolean();
        stateDescriptionProvider.setReadOnly(new ChannelUID(thing.getUID(), CHANNEL_LIVE_TRACKING_DURATION),
                trackerReadOnly);

        if (trackerDetailsGuard.getCached() != null) {
            return;
        }
        updateStringChannel(CHANNEL_TRACKER_STATE, json, FIELD_TRACKER_STATE, false);
        updateStringChannel(CHANNEL_CHARGING_STATE, json, FIELD_CHARGING_STATE, false);
        updateStringChannel(CHANNEL_BATTERY_STATE, json, FIELD_BATTERY_STATE, false);
        updateStringChannel(CHANNEL_TRACKER_STATE_REASON, json, FIELD_STATE_REASON, false);
        updateStringChannel(CHANNEL_ZONE_ID, json, FIELD_PRIORITIZED_ZONE_ID, false);
        updateStringChannel(CHANNEL_ZONE_TYPE, json, FIELD_PRIORITIZED_ZONE_TYPE, false);

        updateEpochChannel(CHANNEL_ZONE_LAST_SEEN_AT, json, FIELD_PRIORITIZED_ZONE_LAST_SEEN_AT);
        updateEpochChannel(CHANNEL_ZONE_ENTERED_AT, json, FIELD_PRIORITIZED_ZONE_ENTERED_AT);
        updateStringChannel(CHANNEL_POWER_SAVING_ZONE_ID, json, FIELD_POWER_SAVING_ZONE_ID, false);
    }

    /**
     * Whether any channel {@link #pollTrackerDetails} still writes -- {@code battery-save-mode},
     * {@code live-tracking-duration} or one of the seed-once Tracker Status channels -- is linked. Once the first
     * poll has seeded the Thing properties and Tracker Status, later polls skip the whole REST call unless this is
     * true, mirroring the same-purpose check in
     * {@link #pollHwReport}/{@link #pollPositionReport}/{@link #pollHealthOverview}.
     */
    private boolean isAnyTrackerDetailsChannelLinked() {
        return isLinked(CHANNEL_BATTERY_SAVE_MODE) || isLinked(CHANNEL_LIVE_TRACKING_DURATION)
                || isLinked(CHANNEL_TRACKER_STATE) || isLinked(CHANNEL_CHARGING_STATE)
                || isLinked(CHANNEL_BATTERY_STATE) || isLinked(CHANNEL_TRACKER_STATE_REASON)
                || isLinked(CHANNEL_ZONE_ID) || isLinked(CHANNEL_ZONE_TYPE) || isLinked(CHANNEL_ZONE_ENTERED_AT)
                || isLinked(CHANNEL_ZONE_LAST_SEEN_AT) || isLinked(CHANNEL_POWER_SAVING_ZONE_ID);
    }

    /**
     * Applies the descriptive {@code tracker/{trackerId}} fields as Thing properties rather than channels: they
     * describe the hardware/account relationship, change at most across an OTA firmware update or an ownership
     * transfer, and carry no rule or charting value. {@link #updateProperties} informs the framework only when a
     * value actually changed, so running this on every {@code tracker/{trackerId}} poll is cheap and still picks
     * up a firmware bump (or similar) on its own.
     */
    private void applyDeviceInfoProperties(JsonObject json) {
        Map<String, String> props = new HashMap<>();
        putStringProperty(props, Thing.PROPERTY_MODEL_ID, json, FIELD_MODEL_NUMBER);
        putStringProperty(props, PROPERTY_HARDWARE_EDITION, json, FIELD_HW_EDITION);
        putStringProperty(props, Thing.PROPERTY_FIRMWARE_VERSION, json, FIELD_FW_VERSION);
        putStringProperty(props, PROPERTY_GEOFENCE_SENSITIVITY, json, FIELD_GEOFENCE_SENSITIVITY);
        putJoinedArrayProperty(props, PROPERTY_CAPABILITIES, json, FIELD_CAPABILITIES);
        putJoinedArrayProperty(props, PROPERTY_SUPPORTED_GEOFENCE_TYPES, json, FIELD_SUPPORTED_GEOFENCE_TYPES);
        putStringProperty(props, PROPERTY_SELF_TEST_AVAILABLE, json, FIELD_SELF_TEST_AVAILABLE);
        putStringProperty(props, Thing.PROPERTY_MAC_ADDRESS, json, FIELD_BLUETOOTH_MAC);
        putStringProperty(props, PROPERTY_TRACKER_READ_ONLY, json, FIELD_READ_ONLY);
        putEpochStringProperty(props, PROPERTY_TRACKER_READ_ONLY_SINCE, json, FIELD_READ_ONLY_SINCE);
        if (!props.isEmpty()) {
            updateProperties(props);
        }
    }

    private static void putStringProperty(Map<String, String> props, String key, JsonObject json, String field) {
        if (json.has(field) && !json.get(field).isJsonNull()) {
            props.put(key, json.get(field).getAsString());
        }
    }

    /**
     * Joins a JSON array field's elements with commas into a single Thing property value. Mirrors
     * {@link #updateJoinedArrayChannel} but writes to a property map instead of a channel.
     */
    private static void putJoinedArrayProperty(Map<String, String> props, String key, JsonObject json, String field) {
        if (!json.has(field) || !json.get(field).isJsonArray()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonElement el : json.get(field).getAsJsonArray()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(el.getAsString());
        }
        props.put(key, sb.toString());
    }

    /** Formats an epoch-seconds JSON field as an ISO-8601 instant string Thing property. */
    private static void putEpochStringProperty(Map<String, String> props, String key, JsonObject json, String field) {
        if (json.has(field) && !json.get(field).isJsonNull()) {
            props.put(key, Instant.ofEpochSecond(json.get(field).getAsLong()).toString());
        }
    }

    /**
     * Sets or actively clears a String Thing property from a JSON field.
     */
    private void putOrClearStringProperty(String key, JsonObject json, String field) {
        updateProperty(key,
                json.has(field) && !json.get(field).isJsonNull() && json.get(field).isJsonPrimitive()
                        ? json.get(field).getAsString()
                        : null);
    }

    /** Joined-array counterpart to {@link #putOrClearStringProperty} -- see its javadoc. */
    private void putOrClearJoinedArrayProperty(String key, JsonObject json, String field) {
        if (!json.has(field) || !json.get(field).isJsonArray()) {
            updateProperty(key, null);
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonElement el : json.get(field).getAsJsonArray()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(el.getAsString());
        }
        updateProperty(key, sb.toString());
    }

    /**
     * Updates {@link #CHANNEL_BATTERY_SAVE_MODE} from a {@code tracker/{trackerId}} payload -- from either the
     * device-info poll (via {@link #applyTrackerDetails}) or the response to a {@link #setBatterySaveMode} write.
     * No-ops if the field is absent or JSON null.
     */
    private void applyBatterySaveMode(JsonObject json) {
        if (isLinked(CHANNEL_BATTERY_SAVE_MODE) && json.has(FIELD_BATTERY_SAVE_MODE)
                && !json.get(FIELD_BATTERY_SAVE_MODE).isJsonNull()) {
            updateState(CHANNEL_BATTERY_SAVE_MODE, OnOffType.from(json.get(FIELD_BATTERY_SAVE_MODE).getAsBoolean()));
        }
    }

    /**
     * Updates {@link #CHANNEL_LIVE_TRACKING_DURATION} from a {@code tracker/{trackerId}} payload -- from either the
     * device-info poll (via {@link #applyTrackerDetails}) or the response to a {@link #setLiveTrackingDuration}
     * write. {@code custom_lt_timeout} is absent until the duration has been set once, which leaves the channel
     * untouched; an explicit JSON null sets it to {@link UnDefType#NULL}.
     */
    private void applyLiveTrackingDuration(JsonObject json) {
        JsonElement el = json.get(FIELD_CUSTOM_LT_TIMEOUT);
        if (el == null || !isLinked(CHANNEL_LIVE_TRACKING_DURATION)) {
            return;
        }
        if (el.isJsonNull()) {
            updateState(CHANNEL_LIVE_TRACKING_DURATION, UnDefType.NULL);
        } else {
            updateState(CHANNEL_LIVE_TRACKING_DURATION, new QuantityType<>(el.getAsInt(), Units.SECOND));
        }
    }

    /**
     * Polls the hardware report and updates the battery level channel. On {@link PollGuard.AcquireResult#COOLDOWN},
     * re-applies the cached response instead of doing nothing; on {@link PollGuard.AcquireResult#IN_PROGRESS}, a fresh
     * response is already in flight, so the cache is left untouched.
     */
    protected void pollHwReport(TractiveAccountHandler bridge) {
        if (!isLinked(CHANNEL_BATTERY_LEVEL) && !isLinked(CHANNEL_TEMPERATURE_STATE)
                && !isLinked(CHANNEL_CLIP_MOUNTED_STATE)) {
            return;
        }
        PollGuard.AcquireResult result = hwReportGuard.tryAcquire();
        if (result == PollGuard.AcquireResult.COOLDOWN) {
            JsonObject cached = hwReportGuard.getCached();
            if (cached != null) {
                logger.debug("Hw report poll skipped (cooldown, cached response is {} s old): re-applying",
                        hwReportGuard.getCacheAgeMs() / 1000);
                applyHwReport(cached);
            }
            return;
        }
        if (result == PollGuard.AcquireResult.IN_PROGRESS) {
            logger.trace("Skipping hw report poll: already in progress");
            return;
        }
        SharedBudgetResult budget = tryConsumeSharedBudget(bridge, hwReportGuard, this::applyHwReport,
                "Hw report poll");
        if (!budget.proceed()) {
            return;
        }
        try {
            JsonObject json = getJson(bridge, API_BASE_URL + "device_hw_report/" + trackerId + "/",
                    budget.bucketForCall());
            if (json != null) {
                hwReportGuard.setCached(json);
                applyHwReport(json);
            }
        } finally {
            hwReportGuard.release();
        }
    }

    /**
     * Polls the position report and updates the position channel group. On {@link PollGuard.AcquireResult#COOLDOWN},
     * re-applies the cached response instead of doing nothing; on {@link PollGuard.AcquireResult#IN_PROGRESS}, a fresh
     * response is already in flight, so the cache is left untouched.
     */
    protected void pollPositionReport(TractiveAccountHandler bridge) {
        if (!positionGroupLinked) {
            return;
        }
        PollGuard.AcquireResult result = positionReportGuard.tryAcquire();
        if (result == PollGuard.AcquireResult.COOLDOWN) {
            JsonObject cached = positionReportGuard.getCached();
            if (cached != null) {
                logger.debug("Position report poll skipped (cooldown, cached response is {} s old): re-applying",
                        positionReportGuard.getCacheAgeMs() / 1000);
                applyPositionReport(cached);
            }
            return;
        }
        if (result == PollGuard.AcquireResult.IN_PROGRESS) {
            logger.trace("Skipping position report poll: already in progress");
            return;
        }
        SharedBudgetResult budget = tryConsumeSharedBudget(bridge, positionReportGuard, this::applyPositionReport,
                "Position report poll");
        if (!budget.proceed()) {
            return;
        }
        try {
            JsonObject json = getJson(bridge, API_BASE_URL + "device_pos_report/" + trackerId, budget.bucketForCall());
            if (json != null) {
                positionReportGuard.setCached(json);
                applyPositionReport(json);
            }
        } finally {
            positionReportGuard.release();
        }
    }

    /**
     * Polls the health overview from the APS API and delegates to {@link #applyHealthOverview}. On
     * {@link PollGuard.AcquireResult#COOLDOWN}, re-applies the cached response instead of doing nothing; on
     * {@link PollGuard.AcquireResult#IN_PROGRESS}, a fresh response is already in flight, so the cache is left
     * untouched.
     */
    protected void pollHealthOverview(TractiveAccountHandler bridge) {
        if (!healthOverviewLinked) {
            return;
        }
        PollGuard.AcquireResult result = healthOverviewGuard.tryAcquire();
        if (result == PollGuard.AcquireResult.COOLDOWN) {
            JsonObject cached = healthOverviewGuard.getCached();
            if (cached != null) {
                logger.debug("Health overview poll skipped (cooldown, cached response is {} s old): re-applying",
                        healthOverviewGuard.getCacheAgeMs() / 1000);
                applyHealthOverview(cached);
            }
            return;
        }
        if (result == PollGuard.AcquireResult.IN_PROGRESS) {
            logger.trace("Skipping health overview poll: already in progress");
            return;
        }
        try {
            JsonObject json = getJson(bridge, APS_BASE_URL + "pet/" + trackedPetId + "/health/overview", null);
            if (json != null) {
                healthOverviewGuard.setCached(json);
                applyHealthOverview(json);
            }
        } finally {
            healthOverviewGuard.release();
        }
    }

    /**
     * Applies a health overview payload if its {@code activityDataSyncedAt} is not older than the one already
     * applied -- same apply-if-newer guard as {@link #applyPositionReport}/{@link #applyHwReport}: both REST and the
     * real-time channel can independently deliver this data, and either can occasionally be the first to have a fresher
     * sync. Falls through to applying unconditionally if the field is missing entirely, since there's nothing to
     * compare against.
     */
    private void applyHealthOverviewIfNewer(JsonObject json) {
        JsonElement syncedEl = json.get(FIELD_ACTIVITY_DATA_SYNCED_AT);
        if (syncedEl != null && !syncedEl.isJsonNull()) {
            Instant syncedAt = parseFlexibleInstant(syncedEl);
            Instant lastApplied = lastAppliedHealthSyncedAt;
            if (lastApplied != null && syncedAt.isBefore(lastApplied)) {
                logger.debug("Ignoring health overview: activityDataSyncedAt {} is older than already-applied {}",
                        syncedAt, lastApplied);
                return;
            }
            lastAppliedHealthSyncedAt = syncedAt;
        }
        applyHealthOverview(json);
    }

    /**
     * Applies a health overview payload to the thing's channels. Called from both the REST poll
     * path and the real-time channel path (channel events unwrap the {@code data} key before calling).
     *
     * The data points in this overview may differ from tracker type to tracker type.
     *
     * @param json the health overview payload, already unwrapped
     */
    protected abstract void applyHealthOverview(JsonObject json);

    /**
     * Applies a {@code device_pos_report} payload to the position channel group.
     */
    protected void applyPositionReport(JsonObject json) {
        logger.trace("Applying position report: {}", json);
        JsonElement reportTimeEl = json.get(FIELD_TIME);
        if (reportTimeEl != null && !reportTimeEl.isJsonNull()) {
            long reportTime = reportTimeEl.getAsLong();
            Long lastApplied = lastAppliedPositionTime;
            if (lastApplied != null && reportTime < lastApplied) {
                logger.debug("Ignoring position report: time {} is older than already-applied {}", reportTime,
                        lastApplied);
                return;
            }
            lastAppliedPositionTime = reportTime;
        }
        if (json.has(FIELD_LATLONG)) {
            JsonArray ll = json.get(FIELD_LATLONG).getAsJsonArray();
            if (ll.size() == 2) {
                DecimalType lat = new DecimalType(ll.get(0).getAsDouble());
                DecimalType lon = new DecimalType(ll.get(1).getAsDouble());
                PointType point;
                if (json.has(FIELD_ALTITUDE) && !json.get(FIELD_ALTITUDE).isJsonNull()) {
                    point = new PointType(lat, lon, new DecimalType(json.get(FIELD_ALTITUDE).getAsDouble()));
                } else {
                    point = new PointType(lat, lon);
                }
                if (isLinked(CHANNEL_LOCATION)) {
                    updateState(CHANNEL_LOCATION, point);
                }
                updateEpochChannel(CHANNEL_LAST_POSITION_TIME, json, FIELD_TIME);
            }
        }
        if (json.has(FIELD_SPEED)) {
            JsonElement speedEl = json.get(FIELD_SPEED);
            if (speedEl.isJsonNull()) {
                logger.trace("speed `null`, treating as 0 m/s");
                if (isLinked(CHANNEL_SPEED)) {
                    updateState(CHANNEL_SPEED, new QuantityType<>(0, Units.METRE_PER_SECOND));
                }
            } else {
                if (isLinked(CHANNEL_SPEED)) {
                    updateState(CHANNEL_SPEED, new QuantityType<>(speedEl.getAsDouble(), Units.METRE_PER_SECOND));
                }
            }
        }
        updateStringChannel(CHANNEL_SENSOR_USED, json, FIELD_SENSOR_USED, true);
        String uncertaintyField = json.has(FIELD_POS_UNCERTAINTY) ? FIELD_POS_UNCERTAINTY : FIELD_ACCURACY;
        if (isLinked(CHANNEL_POSITION_ACCURACY) && json.has(uncertaintyField)
                && !json.get(uncertaintyField).isJsonNull()) {
            updateState(CHANNEL_POSITION_ACCURACY,
                    new QuantityType<>(json.get(uncertaintyField).getAsDouble(), SIUnits.METRE));
        }
        updateStringChannel(CHANNEL_NEARBY_USER_ID, json, FIELD_NEARBY_USER_ID, true);
        updateJoinedArrayChannel(CHANNEL_POSITION_STATUS, json, FIELD_POS_STATUS);
    }

    /**
     * Applies a {@code device_hw_report} payload to the hardware channel group.
     */
    protected void applyHwReport(JsonObject json) {
        logger.trace("Applying hw report: {}", json);
        JsonElement reportTimeEl = json.get(FIELD_TIME);
        if (reportTimeEl != null && !reportTimeEl.isJsonNull()) {
            long reportTime = reportTimeEl.getAsLong();
            Long lastApplied = lastAppliedHwTime;
            if (lastApplied != null && reportTime < lastApplied) {
                logger.debug("Ignoring hw report: time {} is older than already-applied {}", reportTime, lastApplied);
                return;
            }
            lastAppliedHwTime = reportTime;
        }
        if (isLinked(CHANNEL_BATTERY_LEVEL) && json.has(FIELD_BATTERY_LEVEL)
                && !json.get(FIELD_BATTERY_LEVEL).isJsonNull()) {
            updateState(CHANNEL_BATTERY_LEVEL, new DecimalType(json.get(FIELD_BATTERY_LEVEL).getAsInt()));
        }
        updateStringChannel(CHANNEL_TEMPERATURE_STATE, json, FIELD_TEMPERATURE_STATE, true);
        updateStringChannel(CHANNEL_CLIP_MOUNTED_STATE, json, FIELD_CLIP_MOUNTED_STATE, true);
    }

    /**
     * Triggers an immediate position report refresh outside the polling schedule.
     * Intended to be called from the tracker model's {@code ThingActions} implementation (e.g.
     * {@link org.openhab.binding.tractive.internal.action.TractiveDog6Actions} for the Dog 6).
     */
    public void refreshPosition() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge != null) {
            pollPositionReport(bridge);
        }
    }

    /**
     * Updates a Switch channel from a nested tracker_status control object's "active" field
     * (led_control/buzzer_control/live_tracking) — the only confirmed source of real device
     * state for the three command switches; the synchronous command response is not reliable.
     *
     * A buzzer or LED whose time has run out is still reported as {@code active: true} for one more push, with
     * {@code remaining} at 0, so that combination is treated as OFF (see {@link #isTimedOut}).
     */
    protected void applyControlState(String channelId, JsonObject event, String field) {
        if (!isLinked(channelId) || !event.has(field) || !event.get(field).isJsonObject()) {
            return;
        }
        JsonObject control = event.get(field).getAsJsonObject();
        JsonElement active = control.get(FIELD_ACTIVE);
        if (active != null && !active.isJsonNull()) {
            updateState(channelId, OnOffType.from(active.getAsBoolean() && !isTimedOut(control, field)));
        }
    }

    /**
     * Whether a buzzer or LED control object has run out of time: {@code remaining} is 0 and no command is queued.
     * Live tracking is exempt, and so is any object with {@code pending: true}, since that is the echo of a queued
     * command rather than a status report.
     */
    private boolean isTimedOut(JsonObject control, String field) {
        JsonElement remaining = control.get(FIELD_REMAINING);
        JsonElement pending = control.get(FIELD_PENDING);
        boolean commandQueued = pending != null && !pending.isJsonNull() && pending.getAsBoolean();
        return !COMMAND_LIVE_TRACKING.equals(field) && remaining != null && !remaining.isJsonNull()
                && remaining.getAsDouble() <= 0 && !commandQueued;
    }

    /**
     * Updates the zone channel group from a nested {@code prioritized_zone} object on the real-time channel. REST
     * carries the same data flattened as {@code prioritized_zone_*} top-level fields, handled directly in
     * {@link #pollTrackerDetails(TractiveAccountHandler)}.
     *
     * {@code zone-last-seen-at} is deliberately not read from {@code zone.last_seen_at} here -- that field lags its
     * own sibling position/hardware data within the same push (confirmed from a real capture). It's derived from
     * {@code position.time} instead, in {@link #onChannelEvent}, whenever a position update and a non-null zone
     * co-occur in the same message.
     */
    protected void applyPrioritizedZone(JsonObject event) {
        if (!event.has(FIELD_PRIORITIZED_ZONE) || !event.get(FIELD_PRIORITIZED_ZONE).isJsonObject()) {
            return;
        }
        JsonObject zone = event.get(FIELD_PRIORITIZED_ZONE).getAsJsonObject();
        updateStringChannel(CHANNEL_ZONE_ID, zone, FIELD_ID, true);
        updateStringChannel(CHANNEL_ZONE_TYPE, zone, FIELD_ZONE_TYPE, true);
        updateEpochChannel(CHANNEL_ZONE_ENTERED_AT, zone, FIELD_ZONE_ENTERED_AT);
    }

    /**
     * Updates the Power Saving Zone ID channel from a {@code tracker_status} push. The field appears in up to three
     * places in the same push (top-level, nested under {@code hardware}, nested under {@code position}) and is not
     * always present at the top level -- a raw-capture check across 976 real {@code tracker_status} samples found it
     * present only under {@code hardware} (no top-level copy at all) in ~29% of samples, and wherever more than one
     * copy is present in the same push, they always agree, so falling back to the nested copies is safe.
     */
    protected void applyPowerSavingZoneId(JsonObject event) {
        if (!isLinked(CHANNEL_POWER_SAVING_ZONE_ID)) {
            return;
        }
        JsonElement el = event.get(FIELD_POWER_SAVING_ZONE_ID);
        if ((el == null || el.isJsonNull()) && event.has(FIELD_HARDWARE) && event.get(FIELD_HARDWARE).isJsonObject()) {
            el = event.get(FIELD_HARDWARE).getAsJsonObject().get(FIELD_POWER_SAVING_ZONE_ID);
        }
        if ((el == null || el.isJsonNull()) && event.has(FIELD_POSITION) && event.get(FIELD_POSITION).isJsonObject()) {
            el = event.get(FIELD_POSITION).getAsJsonObject().get(FIELD_POWER_SAVING_ZONE_ID);
        }
        if (el != null && !el.isJsonNull()) {
            updateState(CHANNEL_POWER_SAVING_ZONE_ID, new StringType(el.getAsString()));
        }
    }

    /**
     * Updates a command's timeout/remaining channels from its nested control object
     * ({@code led_control}/{@code buzzer_control}/{@code live_tracking}) in a {@code tracker_status} push.
     * Real-time-channel-only: the synchronous command HTTP response is never parsed (see {@link #sendCommand}'s caller
     * and the class-level notes on why).
     */
    protected void updateControlTiming(String timeoutChannelId, String remainingChannelId, JsonObject event,
            String field) {
        if (!event.has(field) || !event.get(field).isJsonObject()) {
            return;
        }
        JsonObject control = event.get(field).getAsJsonObject();
        if (isLinked(timeoutChannelId)) {
            JsonElement timeout = control.get(FIELD_TIMEOUT);
            if (timeout != null && !timeout.isJsonNull()) {
                updateState(timeoutChannelId, new QuantityType<>(timeout.getAsDouble(), Units.SECOND));
            }
        }
        if (isLinked(remainingChannelId)) {
            JsonElement remaining = control.get(FIELD_REMAINING);
            if (remaining != null && !remaining.isJsonNull()) {
                updateState(remainingChannelId, new QuantityType<>(remaining.getAsDouble(), Units.SECOND));
            }
        }
    }

    /**
     * Updates a command's {@code pending}/{@code reconnecting}/{@code started_at} diagnostic channels from its
     * nested control object ({@code led_control}/{@code buzzer_control}/{@code live_tracking}) in a
     * {@code tracker_status} push. Real-time-channel-only, same reasoning as {@link #updateControlTiming}.
     * {@code reconnecting} has been {@code false} in every real capture taken so far, so its meaning is unconfirmed;
     * {@code started_at} is only present while {@code active} is {@code true}. When the control object is present
     * without it (or with an explicit null), the {@code started_at} channel is set to {@link UnDefType#NULL} so a
     * finished activation's start time doesn't linger.
     */
    protected void updateControlDiagnostics(String pendingChannelId, String reconnectingChannelId,
            String startedAtChannelId, JsonObject event, String field) {
        if (!event.has(field) || !event.get(field).isJsonObject()) {
            return;
        }
        JsonObject control = event.get(field).getAsJsonObject();
        if (isLinked(pendingChannelId)) {
            JsonElement pending = control.get(FIELD_PENDING);
            if (pending != null && !pending.isJsonNull()) {
                updateState(pendingChannelId, OnOffType.from(pending.getAsBoolean()));
            }
        }
        if (isLinked(reconnectingChannelId)) {
            JsonElement reconnecting = control.get(FIELD_RECONNECTING);
            if (reconnecting != null && !reconnecting.isJsonNull()) {
                updateState(reconnectingChannelId, OnOffType.from(reconnecting.getAsBoolean()));
            }
        }
        if (isLinked(startedAtChannelId)) {
            JsonElement startedAt = control.get(FIELD_STARTED_AT);
            if (startedAt == null || startedAt.isJsonNull()) {
                updateState(startedAtChannelId, UnDefType.NULL);
            } else {
                updateEpochChannel(startedAtChannelId, control, FIELD_STARTED_AT);
            }
        }
    }

    /**
     * Reacts to an explicit command-timeout push from Tractive's cloud by forcing the relevant command switch back to
     * OFF -- confirmed only for "an ON attempt timed out"; a failed OFF doesn't appear to produce this message at all,
     * queuing instead (see {@link #scheduleOrCancelAutoOff}). {@code start_failed} never carries a control object
     * of its own, so {@link #applyControlState} can never react to it directly -- in every case observed so far the
     * Item was already correctly OFF from an earlier {@code pending} echo, making this explicit correction redundant in
     * practice, but it remains a safety net.
     */
    protected void applyStartFailed(JsonObject event) {
        if (!event.has(FIELD_COMMAND_TYPE)) {
            return;
        }
        String channelId = switch (event.get(FIELD_COMMAND_TYPE).getAsString()) {
            case VALUE_COMMAND_TYPE_LED -> CHANNEL_LED;
            case VALUE_COMMAND_TYPE_BUZZER -> CHANNEL_BUZZER;
            case VALUE_COMMAND_TYPE_LIVE_TRACKING -> CHANNEL_LIVE_TRACKING;
            default -> null;
        };
        if (channelId == null) {
            return;
        }
        cancelAutoOffTask(channelId);
        String reason = event.has(FIELD_CANCELLATION_REASON) ? event.get(FIELD_CANCELLATION_REASON).getAsString()
                : "unknown";
        logger.info("Command on {} failed to take effect: {}", channelId, reason);
        if (isLinked(channelId)) {
            updateState(channelId, OnOffType.OFF);
        }
    }

    /**
     * Applies a {@code trackable_object/{petId}} payload. Unlike every other {@code applyXxx} method in this class,
     * the data behind this one is never fetched on the recurring timed poll schedule -- see README "Group profile"
     * for the full list of what does trigger a fetch. Most of it is static pet-biographical data with no rule or
     * charting value, so it becomes Thing properties rather than channels; only {@code height}/{@code weight}
     * (occasionally-changing measurements) and {@code home-location} (needs the {@code Location} item type) stay
     * channels.
     *
     * {@code details.read_only} is deliberately not surfaced as its own property: it always agrees with the
     * top-level {@link #FIELD_READ_ONLY}, which {@link #PROPERTY_PET_READ_ONLY} already covers.
     *
     * {@code lim}/{@code ribcage}'s unit is assumed to match {@code details.height}'s convention (metres); this is
     * unconfirmed, since both have been {@code null} in every capture taken so far -- as plain properties, they're
     * recorded as unitless numeric strings.
     *
     * {@code is_walk_sharing_consent_provided} is account-dependent (present only for a shared/invited account, absent
     * (not null) for the pet's own owner account) -- handled, along with nine similarly account-dependent
     * {@code details}/{@code details.activity_settings} fields (a diffed shared- vs. owner-account capture of this
     * same endpoint showed the keys themselves absent, not merely {@code null}), by
     * {@link #putOrClearStringProperty}/{@link #putOrClearJoinedArrayProperty} -- unlike {@link #putStringProperty}
     * etc., these actively clear the property via {@code updateProperty(key, null)} if the bridge's account is ever
     * changed on an existing Thing, rather than leaving a stale value from the prior account.
     */
    protected void applyProfile(JsonObject json) {
        logger.trace("Applying profile: {}", json);
        Map<String, String> props = new HashMap<>();
        putStringProperty(props, PROPERTY_LEADERBOARD_OPT_OUT, json, FIELD_LEADERBOARD_OPT_OUT);
        putStringProperty(props, PROPERTY_PET_READ_ONLY, json, FIELD_READ_ONLY);
        boolean petReadOnly = json.has(FIELD_READ_ONLY) && !json.get(FIELD_READ_ONLY).isJsonNull()
                && json.get(FIELD_READ_ONLY).getAsBoolean();
        stateDescriptionProvider.setReadOnly(new ChannelUID(thing.getUID(), CHANNEL_HEIGHT), petReadOnly);
        stateDescriptionProvider.setReadOnly(new ChannelUID(thing.getUID(), CHANNEL_WEIGHT), petReadOnly);
        putEpochStringProperty(props, PROPERTY_PROFILE_CREATED_AT, json, FIELD_CREATED_AT);
        putOrClearStringProperty(PROPERTY_WALK_SHARING_CONSENT, json, FIELD_IS_WALK_SHARING_CONSENT_PROVIDED);
        if (json.has(FIELD_DETAILS) && json.get(FIELD_DETAILS).isJsonObject()) {
            JsonObject details = json.get(FIELD_DETAILS).getAsJsonObject();
            putStringProperty(props, PROPERTY_PET_NAME, details, FIELD_NAME);
            putStringProperty(props, PROPERTY_GENDER, details, FIELD_GENDER);
            putEpochStringProperty(props, PROPERTY_BIRTHDAY, details, FIELD_BIRTHDAY);
            if (isLinked(CHANNEL_HEIGHT) && details.has(FIELD_HEIGHT) && !details.get(FIELD_HEIGHT).isJsonNull()) {
                updateState(CHANNEL_HEIGHT, new QuantityType<>(details.get(FIELD_HEIGHT).getAsDouble(), SIUnits.METRE));
            }
            if (isLinked(CHANNEL_WEIGHT) && details.has(FIELD_WEIGHT) && !details.get(FIELD_WEIGHT).isJsonNull()) {
                updateState(CHANNEL_WEIGHT, new QuantityType<>(details.get(FIELD_WEIGHT).getAsDouble(), SIUnits.GRAM));
            }
            putStringProperty(props, PROPERTY_NEUTERED, details, FIELD_NEUTERED);
            putJoinedArrayProperty(props, PROPERTY_BREED_IDS, details, FIELD_BREED_IDS);
            putStringProperty(props, PROPERTY_PET_TYPE, details, FIELD_PET_TYPE);
            putStringProperty(props, PROPERTY_CHIP_ID, details, FIELD_CHIP_ID);
            putStringProperty(props, PROPERTY_LIM, details, FIELD_LIM);
            putStringProperty(props, PROPERTY_RIBCAGE, details, FIELD_RIBCAGE);
            putStringProperty(props, PROPERTY_INSTAGRAM_USERNAME, details, FIELD_INSTAGRAM_USERNAME);
            putStringProperty(props, PROPERTY_WEIGHT_IS_DEFAULT, details, FIELD_WEIGHT_IS_DEFAULT);
            putStringProperty(props, PROPERTY_HEIGHT_IS_DEFAULT, details, FIELD_HEIGHT_IS_DEFAULT);
            putStringProperty(props, PROPERTY_PROFILE_PICTURE_ID, details, FIELD_PROFILE_PICTURE_ID);
            putJoinedArrayProperty(props, PROPERTY_GALLERY_PICTURE_IDS, details, FIELD_GALLERY_PICTURE_IDS);
            putOrClearStringProperty(PROPERTY_LENGTH, details, FIELD_LENGTH);
            putOrClearJoinedArrayProperty(PROPERTY_PERSONALITY, details, FIELD_PERSONALITY);
            putOrClearStringProperty(PROPERTY_LOST_OR_DEAD, details, FIELD_LOST_OR_DEAD);
            putOrClearStringProperty(PROPERTY_BIRTHDAY_IS_DEFAULT, details, FIELD_BIRTHDAY_IS_DEFAULT);
            putOrClearStringProperty(PROPERTY_BREED_IS_DEFAULT, details, FIELD_BREED_IS_DEFAULT);
            JsonObject activitySettings = details.has(FIELD_ACTIVITY_SETTINGS)
                    && details.get(FIELD_ACTIVITY_SETTINGS).isJsonObject()
                            ? details.get(FIELD_ACTIVITY_SETTINGS).getAsJsonObject()
                            : new JsonObject();
            putOrClearStringProperty(PROPERTY_ACTIVITY_DAILY_GOAL, activitySettings, FIELD_DAILY_GOAL);
            putOrClearStringProperty(PROPERTY_ACTIVITY_DAILY_DISTANCE_GOAL, activitySettings,
                    FIELD_DAILY_DISTANCE_GOAL);
            putOrClearStringProperty(PROPERTY_ACTIVITY_CATEGORY_THRESHOLDS_OVERRIDE, activitySettings,
                    FIELD_ACTIVITY_CATEGORY_THRESHOLDS_OVERRIDE);
            putOrClearStringProperty(PROPERTY_ACTIVITY_DAILY_MINUTES_GOAL_IS_DEFAULT, activitySettings,
                    FIELD_DAILY_ACTIVE_MINUTES_GOAL_IS_DEFAULT);
        }
        if (isLinked(CHANNEL_HOME_LOCATION) && json.has(FIELD_HOME_LOCATION)
                && json.get(FIELD_HOME_LOCATION).isJsonArray()) {
            JsonArray hl = json.get(FIELD_HOME_LOCATION).getAsJsonArray();
            if (hl.size() == 2) {
                updateState(CHANNEL_HOME_LOCATION, new PointType(new DecimalType(hl.get(0).getAsDouble()),
                        new DecimalType(hl.get(1).getAsDouble())));
            }
        }
        if (!props.isEmpty()) {
            updateProperties(props);
        }
    }

    /**
     * Updates a String channel from a JSON array field by joining its elements with commas. An explicit JSON null
     * sets the channel to {@link UnDefType#NULL}; an absent field leaves it untouched.
     */
    protected void updateJoinedArrayChannel(String channelId, JsonObject json, String field) {
        JsonElement el = json.get(field);
        if (el == null || !isLinked(channelId)) {
            return;
        }
        if (el.isJsonNull()) {
            updateState(channelId, UnDefType.NULL);
        } else if (el.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement item : el.getAsJsonArray()) {
                if (sb.length() > 0) {
                    sb.append(",");
                }
                sb.append(item.getAsString());
            }
            updateState(channelId, new StringType(sb.toString()));
        }
    }

    /**
     * Fetches and applies the pet profile; resolves the bridge internally. On {@link PollGuard.AcquireResult#COOLDOWN},
     * re-applies the cached payload but leaves {@code CHANNEL_PROFILE_LAST_UPDATED} untouched, since no fetch actually
     * happened -- only a real fetch below advances that channel. On {@link PollGuard.AcquireResult#IN_PROGRESS}, a
     * fresh response is already in flight, so the cache is left untouched.
     */
    protected void pollProfile(TractiveAccountHandler bridge) {
        PollGuard.AcquireResult result = profileGuard.tryAcquire();
        if (result == PollGuard.AcquireResult.COOLDOWN) {
            JsonObject cached = profileGuard.getCached();
            if (cached != null) {
                logger.debug("Profile poll skipped (cooldown, cached response is {} s old): re-applying",
                        profileGuard.getCacheAgeMs() / 1000);
                applyProfile(cached);
            }
            return;
        }
        if (result == PollGuard.AcquireResult.IN_PROGRESS) {
            logger.trace("Skipping profile poll: already in progress");
            return;
        }
        SharedBudgetResult budget = tryConsumeSharedBudget(bridge, profileGuard, this::applyProfile, "Profile poll");
        if (!budget.proceed()) {
            return;
        }
        try {
            JsonObject json = getJson(bridge, API_BASE_URL + "trackable_object/" + trackedPetId,
                    budget.bucketForCall());
            if (json != null) {
                profileGuard.setCached(json);
                applyProfile(json);
                if (isLinked(CHANNEL_PROFILE_LAST_UPDATED)) {
                    updateState(CHANNEL_PROFILE_LAST_UPDATED, new DateTimeType());
                }
            }
        } finally {
            profileGuard.release();
        }
    }

    /**
     * Updates the two {@code device-info} subscription channels from a {@code subscription} object the bridge
     * extracted from its periodic {@code user/widget-data} check (see
     * {@link TractiveAccountHandler#checkSubscriptions}). The tracker fetches nothing itself; both
     * {@link #updateStringChannel}/{@link #updateEpochChannel} no-op for an unlinked channel.
     *
     * Also opens or closes the {@link #subscriptionInactive} polling gate, and runs one catch-up poll when the
     * subscription becomes active again so the Thing doesn't wait for the next scheduled cycle.
     */
    @Override
    public void onSubscriptionUpdate(JsonObject subscription) {
        updateStringChannel(CHANNEL_SUBSCRIPTION_STATUS, subscription, FIELD_STATUS, true);
        updateEpochChannel(CHANNEL_SUBSCRIPTION_VALID_TO, subscription, FIELD_VALID_TO);

        boolean wasInactive = subscriptionInactive;
        boolean nowInactive = TractiveAccountHandler.isSubscriptionInactive(subscription);
        subscriptionInactive = nowInactive;
        if (nowInactive && !wasInactive) {
            logger.info(
                    "Subscription is not active; hardware, position and health polling is paused until it is renewed");
        } else if (wasInactive && !nowInactive) {
            logger.info("Subscription is active again; resuming polling");
            taskTracker.track(scheduler.schedule(this::pollAll, 0, TimeUnit.SECONDS));
        }
    }

    /**
     * The real-time channel doesn't replay what was pushed while it was down, so one REST poll recovers the state the
     * tracker reported in the meantime. Runs on the scheduler, not the channel's reader thread, and goes through the
     * same {@link PollGuard}s and shared rate-limit bucket as every other poll.
     */
    @Override
    public void onChannelReconnected() {
        taskTracker.track(scheduler.schedule(this::pollAll, 0, TimeUnit.SECONDS));
    }

    /**
     * Triggers an immediate pet-profile refresh; resolves the bridge internally and delegates to {@link #pollProfile}.
     * Reachable two ways: directly, via the tracker model's {@code ThingActions} implementation (e.g.
     * {@link org.openhab.binding.tractive.internal.action.TractiveDog6Actions}), and indirectly, since
     * {@code TractiveDog6Handler.handleCommand()} also calls this for any {@code REFRESH} command -- the only one of
     * the four {@code refreshXxx} methods reachable that second way, since the Profile group sits outside
     * {@link #pollAll()}.
     */
    public void refreshProfile() {
        TractiveAccountHandler bridge = getAccountHandler();
        if (bridge != null) {
            pollProfile(bridge);
        }
    }

    /**
     * Applies {@code tracker_state_reason} from a {@code tracker_status} push. A push that reports
     * {@code tracker_state} but no reason means the reason was cleared (the tracker left {@code POWER_SAVING},
     * {@code STALE_POSITION}, ...): the real-time channel then omits the key rather than sending {@code null}. A push
     * without {@code tracker_state} is partial, so neither the dormancy flag nor the channel is touched.
     */
    private void applyTrackerStateReason(JsonObject event) {
        JsonElement stateEl = event.get(FIELD_TRACKER_STATE_LIVE);
        boolean stateReported = stateEl != null && !stateEl.isJsonNull();
        boolean reasonPresent = event.has(FIELD_TRACKER_STATE_REASON);
        if (stateReported || reasonPresent) {
            updatePowerSavingFlag(event, FIELD_TRACKER_STATE_REASON);
        }
        if (stateReported && !reasonPresent) {
            if (isLinked(CHANNEL_TRACKER_STATE_REASON)) {
                updateState(CHANNEL_TRACKER_STATE_REASON, UnDefType.NULL);
            }
        } else {
            updateStringChannel(CHANNEL_TRACKER_STATE_REASON, event, FIELD_TRACKER_STATE_REASON, true);
        }
    }

    /**
     * Updates the internally-tracked dormancy flag from a state_reason/tracker_state_reason field --
     * REST calls it {@code state_reason}, the real-time channel calls it {@code tracker_state_reason};
     * same meaning, different key. Backs the auto-off prediction's dormancy gate (see
     * {@link #scheduleOrCancelAutoOff}) -- absence or null means "no special reason", i.e. awake,
     * matching every confirmed capture so far.
     */
    private void updatePowerSavingFlag(JsonObject json, String field) {
        JsonElement el = json.get(field);
        powerSaving = el != null && !el.isJsonNull() && VALUE_STATE_REASON_POWER_SAVING.equals(el.getAsString());
    }

    /**
     * Schedules (or cancels/reschedules) a locally-predicted "OFF" state for a command switch
     * channel, timed off the tracker's own {@code remaining} countdown from a confirmed
     * {@code tracker_status} push. Called directly for all three command channels (buzzer/LED/live-tracking) from
     * {@link #onChannelEvent}. While the tracker is awake, the real {@code tracker_status} confirmation arrives
     * promptly on its own, so the prediction only actually pushes state if the tracker is still believed dormant
     * at the moment the countdown elapses, since the tracker can go dormant partway through an already-running
     * countdown. Every fresh confirmation cancels and (if still active) reschedules the prediction, so a renewal
     * extends it exactly like it extends the real device timer. Also zeroes the paired {@code -remaining}
     * channel when it fires -- without this, that channel is left showing its last real value indefinitely, since
     * {@link #updateControlTiming} only ever writes it from a genuine {@code tracker_status} push, none of which
     * this prediction firing implies will ever arrive.
     */
    private void scheduleOrCancelAutoOff(String onOffChannelId, String remainingTimeChannelId, JsonObject event,
            String field) {
        if (!isLinked(onOffChannelId) || !event.has(field) || !event.get(field).isJsonObject()) {
            return;
        }
        cancelAutoOffTask(onOffChannelId);

        JsonObject control = event.get(field).getAsJsonObject();
        JsonElement active = control.get(FIELD_ACTIVE);
        JsonElement remaining = control.get(FIELD_REMAINING);
        if (active == null || active.isJsonNull() || !active.getAsBoolean() || remaining == null
                || remaining.isJsonNull()) {
            return;
        }
        long delayMillis = Math.round(remaining.getAsDouble() * 1000);
        if (delayMillis <= 0) {
            return;
        }
        autoOffTasks.put(onOffChannelId, taskTracker.track(scheduler.schedule(() -> {
            if (powerSaving) {
                boolean onOffChannelLinked = isLinked(onOffChannelId);
                boolean remainingTimeChannelLinked = isLinked(remainingTimeChannelId);
                if ((onOffChannelLinked || remainingTimeChannelLinked)) {
                    logger.info("Predicting {} auto-off after {}s with no confirmation (tracker believed dormant)",
                            onOffChannelId, remaining.getAsDouble());
                    if (onOffChannelLinked) {
                        updateState(onOffChannelId, OnOffType.OFF);
                    }
                    if (remainingTimeChannelLinked) {
                        updateState(remainingTimeChannelId, new QuantityType<>(0, Units.SECOND));
                    }
                }
            }
        }, delayMillis, TimeUnit.MILLISECONDS)));
    }

    /**
     * Cancels any pending predicted auto-off for the given channel, e.g. because a fresh
     * confirmation superseded it or a {@code start_failed} forced the channel OFF directly.
     */
    private void cancelAutoOffTask(String channelId) {
        ScheduledFuture<?> previous = autoOffTasks.remove(channelId);
        if (previous != null) {
            previous.cancel(false);
        }
    }

    /**
     * Updates a String channel from a JSON field; no-ops if the field is absent. A JSON null sets the channel to
     * {@link UnDefType#NULL} if {@code nullClears}, so a stale value doesn't outlive the report that cleared it, and
     * is ignored otherwise.
     */
    protected void updateStringChannel(String channelId, JsonObject json, String field, boolean nullClears) {
        JsonElement el = json.get(field);
        if (el == null || !isLinked(channelId)) {
            return;
        }
        if (!el.isJsonNull()) {
            updateState(channelId, new StringType(el.getAsString()));
        } else if (nullClears) {
            updateState(channelId, UnDefType.NULL);
        }
    }

    /**
     * Updates a DateTime channel from a Unix epoch integer JSON field.
     */
    protected void updateEpochChannel(String channelId, JsonObject json, String field) {
        if (isLinked(channelId)) {
            JsonElement el = json.get(field);
            if (el != null && !el.isJsonNull()) {
                ZonedDateTime zdt = Instant.ofEpochSecond(el.getAsLong()).atZone(ZoneId.systemDefault());
                updateState(channelId, new DateTimeType(zdt));
            }
        }
    }

    /**
     * Updates a {@link Units#MINUTE} quantity channel from an integer JSON field.
     */
    protected void updateIntMinutesChannel(String channelId, JsonObject json, String field) {
        if (isLinked(channelId)) {
            JsonElement el = json.get(field);
            if (el != null && !el.isJsonNull()) {
                updateState(channelId, new QuantityType<>(el.getAsInt(), Units.MINUTE));
            }
        }
    }

    /**
     * Updates a plain {@link DecimalType} Number channel from an integer JSON field.
     */
    protected void updateIntChannel(String channelId, JsonObject json, String field) {
        if (isLinked(channelId)) {
            JsonElement el = json.get(field);
            if (el != null && !el.isJsonNull()) {
                updateState(channelId, new DecimalType(el.getAsInt()));
            }
        }
    }

    /**
     * Updates a DateTime channel from a field that may be either a Unix epoch (long) or an
     * ISO 8601 string. The REST health endpoint returns epoch; the channel event returns ISO 8601.
     */
    protected void updateTimestampChannel(String channelId, JsonObject json, String field) {
        if (isLinked(channelId)) {
            JsonElement el = json.get(field);
            if (el != null && !el.isJsonNull()) {
                updateState(channelId, new DateTimeType(parseFlexibleInstant(el).atZone(ZoneId.systemDefault())));
            }
        }
    }

    /**
     * Parses a JSON element that may be either a Unix epoch (long) or an ISO 8601 string -- shared by {@link
     * #updateTimestampChannel} and {@link #applyHealthOverviewIfNewer}, which both need to handle {@code
     * activityDataSyncedAt} in either form.
     */
    private static Instant parseFlexibleInstant(JsonElement el) {
        try {
            return Instant.parse(el.getAsString());
        } catch (DateTimeParseException e) {
            return Instant.ofEpochSecond(el.getAsLong());
        }
    }

    /**
     * Sends an authenticated request, retrying once with a fresh token if the first attempt returns HTTP 401 or
     * 403. The API might report a server-side token invalidation as 403 rather than 401; re-authenticating with
     * the still-valid stored credentials resolves it, same as 401.
     *
     * Returns {@code null} if the request could not be completed at all (interrupted, or failed after retries).
     *
     * @param method the HTTP method
     * @param body the JSON request body, or {@code null} for none (GET, or an empty-body PUT)
     * @param sharedBucket the {@link SharedRateLimitBucket} for this call's host, or {@code null} if it has none;
     *            forwarded to {@link TractiveRetryUtil} so HTTP 429 can correct that bucket's local estimate
     */
    private @Nullable ContentResponse sendWithReauth(TractiveAccountHandler bridge, HttpClient httpClient, String url,
            HttpMethod method, @Nullable String body, String logContext, @Nullable SharedRateLimitBucket sharedBucket) {
        String tokenSnapshot = bridge.getAccessToken();
        Supplier<Request> requestFactory = () -> {
            Request request = httpClient.newRequest(url).method(method);
            if (body != null) {
                request.body(new StringRequestContent(CONTENT_TYPE_JSON, body, StandardCharsets.UTF_8));
            }
            return bridge.addAuthHeaders(request);
        };
        try {
            ContentResponse response = TractiveRetryUtil.sendWithRetry(requestFactory, scheduler, logger, sharedBucket)
                    .get();
            int status = response.getStatus();
            if (status == HttpStatus.UNAUTHORIZED_401 || status == HttpStatus.FORBIDDEN_403) {
                if (status == HttpStatus.FORBIDDEN_403) {
                    logger.warn(
                            "{} returned 403, triggering re-auth (server-side token invalidation, not ordinary expiry): {}",
                            logContext, response.getContentAsString());
                } else {
                    logger.debug("{} returned 401, triggering re-auth", logContext);
                }
                bridge.refreshToken(tokenSnapshot);
                response = TractiveRetryUtil.sendWithRetry(requestFactory, scheduler, logger, sharedBucket).get();
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | RuntimeException e) {
            logger.debug("{} failed: {}", logContext, e.getMessage());
            return null;
        }
    }

    /**
     * GET convenience wrapper over {@link #sendWithReauth}.
     */
    private @Nullable ContentResponse sendGetWithReauth(TractiveAccountHandler bridge, HttpClient httpClient,
            String url, String logContext, @Nullable SharedRateLimitBucket sharedBucket) {
        return sendWithReauth(bridge, httpClient, url, HttpMethod.GET, null, logContext, sharedBucket);
    }

    /**
     * Updates {@link #CHANNEL_LAST_CONTACT} to now, unless less than {@link #LAST_CONTACT_MIN_UPDATE_INTERVAL_MS}
     * has passed since the previous update -- see that constant for why. Called from every successful REST call and
     * real-time channel event.
     */
    private void bumpLastContact() {
        if (!isLinked(CHANNEL_LAST_CONTACT)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastContactUpdateMs < LAST_CONTACT_MIN_UPDATE_INTERVAL_MS) {
            return;
        }
        lastContactUpdateMs = now;
        updateState(CHANNEL_LAST_CONTACT, new DateTimeType());
    }

    private @Nullable ContentResponse executeGet(TractiveAccountHandler bridge, String url,
            @Nullable SharedRateLimitBucket sharedBucket) {
        ContentResponse response = sendGetWithReauth(bridge, bridge.getHttpClient(), url, "GET " + url, sharedBucket);
        if (response == null) {
            logger.debug("GET {} could not be completed", url);
            return null;
        }
        int status = response.getStatus();
        if (status != HttpStatus.OK_200) {
            if (status == HttpStatus.TOO_MANY_REQUESTS_429 || status >= HttpStatus.INTERNAL_SERVER_ERROR_500) {
                logger.debug("GET {} returned HTTP {}: {}", url, status, response.getContentAsString());
            } else {
                logger.warn("GET {} returned HTTP {}: {}", url, status, response.getContentAsString());
            }
            return null;
        }
        logger.trace("GET {} → {}", url, response.getContentAsString());
        bumpLastContact();
        return response;
    }
}
