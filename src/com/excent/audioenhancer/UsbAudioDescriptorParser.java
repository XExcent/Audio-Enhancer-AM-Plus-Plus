package com.excent.audioenhancer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure-Java USB Audio Class 1.0/2.0 raw descriptor parser and UAC volume curve math. */
final class UsbAudioDescriptorParser {
    private static final int DESC_CONFIG = 0x02;
    private static final int DESC_INTERFACE = 0x04;
    private static final int DESC_ENDPOINT = 0x05;
    private static final int DESC_CS_INTERFACE = 0x24;
    private static final int DESC_CS_ENDPOINT = 0x25;

    private static final int USB_CLASS_AUDIO = 0x01;
    private static final int SUBCLASS_AUDIOCONTROL = 0x01;
    private static final int SUBCLASS_AUDIOSTREAMING = 0x02;
    private static final int PROTOCOL_UAC2 = 0x20;

    private static final int AC_HEADER = 0x01;
    private static final int AC_INPUT_TERMINAL = 0x02;
    private static final int AC_OUTPUT_TERMINAL = 0x03;
    private static final int AC_MIXER_UNIT = 0x04;
    private static final int AC_SELECTOR_UNIT = 0x05;
    private static final int AC_FEATURE_UNIT = 0x06;
    private static final int AC_CLOCK_SOURCE = 0x0A;
    private static final int AC_CLOCK_SELECTOR = 0x0B;
    private static final int AC_CLOCK_MULTIPLIER = 0x0C;

    private static final int AS_GENERAL = 0x01;
    private static final int AS_FORMAT_TYPE = 0x02;
    private static final int EP_GENERAL = 0x01;

    private static final int TERMINAL_USB_STREAMING = 0x0101;
    private static final int[] STANDARD_SAMPLE_RATES = {
            44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000
    };

    static final int SYNC_NONE = 0;
    static final int SYNC_ASYNC = 1;
    static final int SYNC_ADAPTIVE = 2;
    static final int SYNC_SYNC = 3;

    private UsbAudioDescriptorParser() {}

    static final class ClockInfo {
        final int clockId;
        final int selectorId;
        final int selectorPin; // 1-based input pin when clockSelector > 0

        ClockInfo(int clockId, int selectorId, int selectorPin) {
            this.clockId = clockId;
            this.selectorId = selectorId;
            this.selectorPin = selectorPin;
        }
    }

    static final class FeatureUnitInfo {
        final int unitId;
        final int controlInterface;
        final int channels;
        final boolean hasMasterMute;
        final boolean hasMasterVolume;
        final boolean hasPerChannelVolume;

        FeatureUnitInfo(int unitId, int controlInterface, int channels,
                        boolean hasMasterMute, boolean hasMasterVolume, boolean hasPerChannelVolume) {
            this.unitId = unitId;
            this.controlInterface = controlInterface;
            this.channels = channels;
            this.hasMasterMute = hasMasterMute;
            this.hasMasterVolume = hasMasterVolume;
            this.hasPerChannelVolume = hasPerChannelVolume;
        }

        boolean supportsVolume() {
            return hasMasterVolume || hasPerChannelVolume;
        }
    }

    static final class StreamingAltSetting {
        final int interfaceNumber;
        final int alternateSetting;
        final int uacVersion;
        final int terminalLink;
        final int channels;
        final int subslotBytes;
        final int bitResolution;
        final int outEndpointAddress;
        final int maxPacketSize;
        final int bInterval;
        final int syncType;
        final int feedbackEndpointAddress;
        final int feedbackMaxPacketSize;
        final boolean uac1SamplingFreqControl;
        final List<Integer> discreteRates;
        final ClockInfo clock;
        final FeatureUnitInfo featureUnit;

        StreamingAltSetting(
                int interfaceNumber, int alternateSetting, int uacVersion, int terminalLink,
                int channels, int subslotBytes, int bitResolution,
                int outEndpointAddress, int maxPacketSize, int bInterval, int syncType,
                int feedbackEndpointAddress, int feedbackMaxPacketSize,
                boolean uac1SamplingFreqControl, List<Integer> discreteRates, ClockInfo clock, FeatureUnitInfo featureUnit) {
            this.interfaceNumber = interfaceNumber;
            this.alternateSetting = alternateSetting;
            this.uacVersion = uacVersion;
            this.terminalLink = terminalLink;
            this.channels = channels;
            this.subslotBytes = subslotBytes;
            this.bitResolution = bitResolution;
            this.outEndpointAddress = outEndpointAddress;
            this.maxPacketSize = maxPacketSize;
            this.bInterval = bInterval;
            this.syncType = syncType;
            this.feedbackEndpointAddress = feedbackEndpointAddress;
            this.feedbackMaxPacketSize = feedbackMaxPacketSize;
            this.uac1SamplingFreqControl = uac1SamplingFreqControl;
            this.discreteRates = Collections.unmodifiableList(new ArrayList<>(discreteRates));
            this.clock = clock;
            this.featureUnit = featureUnit;
        }

        boolean supportsRate(int sampleRate, List<Integer> probedClockRates) {
            if (uacVersion == 1) {
                return discreteRates.contains(sampleRate);
            }
            if (probedClockRates != null && !probedClockRates.isEmpty()) {
                return probedClockRates.contains(sampleRate);
            }
            // Fallback before GET_RANGE control query: verify packet capacity can carry this rate.
            return maxPacketSize >= (channels * subslotBytes);
        }
    }

    static final class DeviceProfile {
        final int uacVersion;
        final int controlInterface;
        final List<StreamingAltSetting> playbackAlts;
        final FeatureUnitInfo featureUnit;

        DeviceProfile(int uacVersion, int controlInterface,
                      List<StreamingAltSetting> playbackAlts, FeatureUnitInfo featureUnit) {
            this.uacVersion = uacVersion;
            this.controlInterface = controlInterface;
            this.playbackAlts = Collections.unmodifiableList(new ArrayList<>(playbackAlts));
            this.featureUnit = featureUnit;
        }

        boolean hasPlayback() {
            return !playbackAlts.isEmpty();
        }
    }

    private static final class Entity {
        final int id;
        final int subtype;
        final int terminalType;
        final int channels;
        final int clockId;
        final int[] sources;
        final boolean hasMasterMute, hasMasterVol;
        final int volumeChannels;

        Entity(int id, int subtype, int terminalType, int channels, int clockId,
               int[] sources, boolean hasMasterMute, boolean hasMasterVol, int volumeChannels) {
            this.id = id;
            this.subtype = subtype;
            this.terminalType = terminalType;
            this.channels = channels;
            this.clockId = clockId;
            this.sources = sources;
            this.hasMasterMute = hasMasterMute;
            this.hasMasterVol = hasMasterVol;
            this.volumeChannels = volumeChannels;
        }
    }

    private static final class ClockSelector {
        final int id;
        final int[] inputClockIds;

        ClockSelector(int id, int[] inputClockIds) {
            this.id = id;
            this.inputClockIds = inputClockIds;
        }
    }

    private static final class ClockMultiplier {
        final int id;
        final int sourceClockId;

        ClockMultiplier(int id, int sourceClockId) {
            this.id = id;
            this.sourceClockId = sourceClockId;
        }
    }

    private static final class AltDraft {
        int ifNum, altSetting, ifClass, ifSub, ifProto;
        int terminalLink, channels, subslotBytes, bitRes;
        boolean formatOk;
        boolean singleRoute = true;
        List<Integer> rates = new ArrayList<>();
        int outEp, maxPkt, bInterval = 1, syncType, synchEp;
        int fbEp, fbMaxPkt;
        boolean uac1RateCtrl;
    }

    static DeviceProfile parse(byte[] raw) {
        if (raw == null || raw.length < 4) return null;

        int acIf = -1;
        int acUac = 0;
        Map<Integer, Entity> entities = new HashMap<>();
        Map<Integer, Integer> clockSources = new HashMap<>();
        Map<Integer, ClockSelector> clockSelectors = new HashMap<>();
        Map<Integer, ClockMultiplier> clockMultipliers = new HashMap<>();
        List<AltDraft> drafts = new ArrayList<>();
        AltDraft currentAlt = null;
        int curIfClass = 0, curIfSub = 0, curIfProto = 0, curIfNum = -1, curUac = 0;
        int lastEpAddr = 0;
        // PCM playback remains best-effort, but a partial or conflated graph cannot
        // authorize a gain command. IDs are local to a single AudioControl function.
        boolean complete = true;
        int expectedAcBytes = -1, acBytes = 0;
        Set<Integer> entityIds = new HashSet<>();
        Set<Integer> interfaceAlts = new HashSet<>();
        Set<Integer> uac1Streams = new HashSet<>();

        int off = 0;
        while (off + 2 <= raw.length) {
            int len = raw[off] & 0xFF;
            if (len < 2 || off + len > raw.length) break;
            int type = raw[off + 1] & 0xFF;

            if (type == DESC_CONFIG) {
                complete &= len >= 9 && acIf < 0 && u16(raw, off + 2) == raw.length - off;
            } else if ((type == DESC_INTERFACE && len < 9)
                    || (type == DESC_CS_INTERFACE && len < 3)) {
                complete = false;
            } else if (type == DESC_INTERFACE) {
                curIfNum = raw[off + 2] & 0xFF;
                int altSetting = raw[off + 3] & 0xFF;
                curIfClass = raw[off + 5] & 0xFF;
                curIfSub = raw[off + 6] & 0xFF;
                curIfProto = raw[off + 7] & 0xFF;
                lastEpAddr = 0;
                complete &= interfaceAlts.add(curIfNum << 8 | altSetting);

                if (curIfClass == USB_CLASS_AUDIO && curIfSub == SUBCLASS_AUDIOCONTROL) {
                    complete &= acIf < 0 && altSetting == 0
                            && (curIfProto == 0 || curIfProto == PROTOCOL_UAC2);
                    if (acIf < 0) acIf = curIfNum;
                    if (curIfProto == PROTOCOL_UAC2) acUac = 2;
                    else if (acUac == 0) acUac = 1;
                    currentAlt = null;
                } else if (curIfClass == USB_CLASS_AUDIO && curIfSub == SUBCLASS_AUDIOSTREAMING) {
                    curUac = (curIfProto == PROTOCOL_UAC2) ? 2 : (acUac != 0 ? acUac : 1);
                    if (altSetting > 0) {
                        currentAlt = new AltDraft();
                        currentAlt.ifNum = curIfNum;
                        currentAlt.altSetting = altSetting;
                        currentAlt.ifClass = curIfClass;
                        currentAlt.ifSub = curIfSub;
                        currentAlt.ifProto = curIfProto;
                        drafts.add(currentAlt);
                    } else {
                        currentAlt = null;
                    }
                } else {
                    currentAlt = null;
                }
            } else if (type == DESC_CS_INTERFACE && curIfClass == USB_CLASS_AUDIO && len >= 3) {
                int subtype = raw[off + 2] & 0xFF;
                if (curIfSub == SUBCLASS_AUDIOCONTROL) {
                    int effUac = (curIfProto == PROTOCOL_UAC2) ? 2 : (acUac != 0 ? acUac : 1);
                    if (subtype == AC_HEADER && len >= 5) {
                        int bcd = u16(raw, off + 3);
                        complete &= acBytes == 0 && (effUac == 2
                                ? bcd == 0x0200 && len == 9
                                : bcd == 0x0100 && len >= 8 && len == 8 + (raw[off + 7] & 255));
                        if (complete) {
                            expectedAcBytes = u16(raw, off + (effUac == 2 ? 6 : 5));
                            if (effUac == 1) {
                                for (int i = 8; i < len; i++) uac1Streams.add(raw[off + i] & 255);
                            }
                        }
                        if (bcd >= 0x0200) {
                            acUac = 2;
                            effUac = 2;
                        } else if (acUac == 0) {
                            acUac = 1;
                        }
                    } else {
                        int id = len < 4 ? 0 : raw[off + 3] & 255;
                        complete &= id != 0 && entityIds.add(id);
                        complete &= parseAcEntity(raw, off, len, effUac, subtype, entities,
                                clockSources, clockSelectors, clockMultipliers);
                    }
                    acBytes += len;
                } else if (curIfSub == SUBCLASS_AUDIOSTREAMING && currentAlt != null) {
                    int effUac = currentAlt.ifProto == PROTOCOL_UAC2 ? 2 : (acUac != 0 ? acUac : curUac);
                    if (subtype == AS_GENERAL) {
                        currentAlt.singleRoute &= currentAlt.terminalLink == 0
                                && len == (effUac == 2 ? 16 : 7) && raw[off + 3] != 0;
                        if (effUac == 2 && len >= 16) {
                            currentAlt.terminalLink = raw[off + 3] & 0xFF;
                            int fmtType = raw[off + 5] & 0xFF;
                            long bmFormats = u32(raw, off + 6);
                            currentAlt.channels = raw[off + 10] & 0xFF;
                            currentAlt.formatOk = (fmtType == 1) && ((bmFormats & 0x1L) != 0);
                        } else if (effUac == 1 && len >= 7) {
                            currentAlt.terminalLink = raw[off + 3] & 0xFF;
                            int fmtTag = u16(raw, off + 5);
                            currentAlt.formatOk = (fmtTag == 1);
                        }
                    } else if (subtype == AS_FORMAT_TYPE && len >= 6) {
                        int fmtType = raw[off + 3] & 0xFF;
                        if (fmtType == 1) {
                            if (effUac == 2) {
                                currentAlt.subslotBytes = raw[off + 4] & 0xFF;
                                currentAlt.bitRes = raw[off + 5] & 0xFF;
                            } else if (len >= 8) {
                                currentAlt.channels = raw[off + 4] & 0xFF;
                                currentAlt.subslotBytes = raw[off + 5] & 0xFF;
                                currentAlt.bitRes = raw[off + 6] & 0xFF;
                                int samType = raw[off + 7] & 0xFF;
                                if (samType == 0 && len >= 14) {
                                    int minHz = u24(raw, off + 8);
                                    int maxHz = u24(raw, off + 11);
                                    for (int rate : STANDARD_SAMPLE_RATES) {
                                        if (rate >= minHz && rate <= maxHz) currentAlt.rates.add(rate);
                                    }
                                } else {
                                    for (int i = 0; i < samType && off + 8 + i * 3 + 3 <= off + len; i++) {
                                        currentAlt.rates.add(u24(raw, off + 8 + i * 3));
                                    }
                                }
                            }
                        } else {
                            currentAlt.formatOk = false;
                        }
                    }
                }
            } else if (type == DESC_ENDPOINT && currentAlt != null && len >= 7) {
                int epAddr = raw[off + 2] & 0xFF;
                int attrs = raw[off + 3] & 0xFF;
                int xfer = attrs & 0x03;
                if (xfer == 1) {
                    int sync = (attrs >> 2) & 0x03;
                    int usage = (attrs >> 4) & 0x03;
                    int rawMax = u16(raw, off + 4);
                    int mult = 1 + ((rawMax >> 11) & 0x03);
                    int maxPkt = (rawMax & 0x07FF) * mult;
                    int interval = raw[off + 6] & 0xFF;
                    boolean isIn = (epAddr & 0x80) != 0;

                    if (!isIn && usage == 0) {
                        currentAlt.singleRoute &= currentAlt.outEp == 0;
                        currentAlt.outEp = epAddr;
                        currentAlt.maxPkt = maxPkt;
                        currentAlt.bInterval = interval > 0 ? interval : 1;
                        currentAlt.syncType = sync;
                        if (len >= 9) {
                            currentAlt.synchEp = raw[off + 8] & 0xFF;
                        }
                        lastEpAddr = epAddr;
                    } else if (isIn && (usage == 1 || (usage == 0 && epAddr == currentAlt.synchEp))) {
                        currentAlt.fbEp = epAddr;
                        currentAlt.fbMaxPkt = maxPkt;
                        lastEpAddr = epAddr;
                    } else {
                        lastEpAddr = 0;
                    }
                } else {
                    lastEpAddr = 0;
                }
            } else if (type == DESC_CS_ENDPOINT && currentAlt != null && len >= 4) {
                int subtype = raw[off + 2] & 0xFF;
                int effUac = currentAlt.ifProto == PROTOCOL_UAC2 ? 2 : (acUac != 0 ? acUac : 1);
                if (effUac == 1 && subtype == EP_GENERAL && lastEpAddr == currentAlt.outEp) {
                    int attrs = raw[off + 3] & 0xFF;
                    currentAlt.uac1RateCtrl = (attrs & 0x01) != 0;
                }
            }

            off += len;
        }

        if (acIf < 0) return null;
        int profileUac = acUac != 0 ? acUac : 1;
        complete &= off == raw.length && acBytes == expectedAcBytes;
        for (Entity e : entities.values()) {
            for (int source : e.sources) {
                Entity upstream = entities.get(source);
                if (upstream == null || upstream.subtype == AC_OUTPUT_TERMINAL) complete = false;
            }
        }

        List<StreamingAltSetting> alts = new ArrayList<>();
        FeatureUnitInfo playbackFu = null;

        for (AltDraft draft : drafts) {
            if (!draft.formatOk || draft.outEp == 0 || draft.channels <= 0) continue;
            if (draft.bitRes < 16 || draft.bitRes > draft.subslotBytes * 8 || draft.bInterval > 7) continue;
            if (draft.subslotBytes != 2 && draft.subslotBytes != 3 && draft.subslotBytes != 4) continue;
            Entity term = entities.get(draft.terminalLink);
            if (term != null && (term.subtype != AC_INPUT_TERMINAL || term.terminalType != TERMINAL_USB_STREAMING)) {
                continue;
            }
            int effUac = draft.ifProto == PROTOCOL_UAC2 ? 2 : profileUac;
            if (effUac == 1 && draft.rates.isEmpty()) continue;

            ClockInfo clock = resolveClock(term != null ? term.clockId : 0, clockSources, clockSelectors, clockMultipliers);
            FeatureUnitInfo fu = complete && draft.singleRoute && draft.ifNum != acIf
                    && draft.ifProto == (profileUac == 2 ? PROTOCOL_UAC2 : 0)
                    && (profileUac == 2 || uac1Streams.contains(draft.ifNum))
                    ? findPlaybackFeatureUnit(term, acIf, draft.channels, entities) : null;
            StreamingAltSetting alt = new StreamingAltSetting(
                    draft.ifNum, draft.altSetting, effUac, draft.terminalLink,
                    draft.channels, draft.subslotBytes, draft.bitRes,
                    draft.outEp, draft.maxPkt, draft.bInterval, draft.syncType,
                    draft.fbEp, draft.fbMaxPkt, draft.uac1RateCtrl, draft.rates, clock, fu);
            // The device summary must not borrow volume support from a different alt.
            if (alts.isEmpty()) playbackFu = fu;
            else if (fu == null || (playbackFu != null && playbackFu.unitId != fu.unitId)) playbackFu = null;
            alts.add(alt);
        }

        if (alts.isEmpty()) return null;
        return new DeviceProfile(profileUac, acIf, alts, playbackFu);
    }

    private static boolean parseAcEntity(
            byte[] raw, int off, int len, int uac, int subtype,
            Map<Integer, Entity> entities,
            Map<Integer, Integer> clockSources,
            Map<Integer, ClockSelector> clockSelectors,
            Map<Integer, ClockMultiplier> clockMultipliers) {
        if (len < 4) return false;
        int id = raw[off + 3] & 0xFF;
        if (subtype == AC_INPUT_TERMINAL) {
            int required = uac == 2 ? 17 : 12;
            if (len < required) return false;
            int clkId = uac == 2 ? raw[off + 7] & 255 : 0;
            int ch = raw[off + (uac == 2 ? 8 : 7)] & 255;
            entities.put(id, new Entity(id, subtype, u16(raw, off + 4), ch, clkId, new int[0], false, false, 0));
            return len == required;
        } else if (subtype == AC_OUTPUT_TERMINAL) {
            int required = uac == 2 ? 12 : 9;
            if (len < required) return false;
            int srcId = raw[off + 7] & 255;
            int clkId = uac == 2 ? raw[off + 8] & 255 : 0;
            entities.put(id, new Entity(id, subtype, u16(raw, off + 4), 0, clkId, new int[]{srcId}, false, false, 0));
            return len == required;
        } else if (subtype == AC_FEATURE_UNIT && len >= 8) {
            int srcId = raw[off + 4] & 0xFF;
            int size = uac == 2 ? 4 : raw[off + 5] & 255;
            int controls = len - (uac == 2 ? 6 : 7); // exclude header and iFeature
            if (size == 0 || size > 4 || controls < size || controls % size != 0) return false;
            int master = off + (uac == 2 ? 5 : 6);
            int muteMask = uac == 2 ? 3 : 1;
            int volumeMask = uac == 2 ? 12 : 2;
            long flags = readSizedLe(raw, master, size);
            boolean masterMute = (flags & muteMask) == muteMask;
            boolean masterVol = (flags & volumeMask) == volumeMask;
            int volumeChannels = 0;
            for (int p = master + size; p < master + controls; p += size) {
                if ((readSizedLe(raw, p, size) & volumeMask) != volumeMask) break;
                volumeChannels++;
            }
            entities.put(id, new Entity(id, subtype, 0, controls / size - 1, 0,
                    new int[]{srcId}, masterMute, masterVol, volumeChannels));
        } else if ((subtype == AC_MIXER_UNIT || subtype == AC_SELECTOR_UNIT) && len >= 6) {
            int nPins = raw[off + 4] & 0xFF;
            if (nPins == 0 || len < nPins + (uac == 2 ? 7 : 6)) return false;
            int[] arr = new int[nPins];
            for (int i = 0; i < nPins; i++) arr[i] = raw[off + 5 + i] & 255;
            entities.put(id, new Entity(id, subtype, 0, 0, 0, arr, false, false, 0));
        } else if (uac == 2 && subtype == AC_CLOCK_SOURCE && len >= 8) {
            clockSources.put(id, raw[off + 4] & 0xFF);
        } else if (uac == 2 && subtype == AC_CLOCK_SELECTOR && len >= 7) {
            int nPins = raw[off + 4] & 0xFF;
            int[] pins = new int[Math.min(nPins, Math.max(0, len - 5))];
            for (int i = 0; i < pins.length; i++) pins[i] = raw[off + 5 + i] & 0xFF;
            clockSelectors.put(id, new ClockSelector(id, pins));
        } else if (uac == 2 && subtype == AC_CLOCK_MULTIPLIER && len >= 7) {
            clockMultipliers.put(id, new ClockMultiplier(id, raw[off + 4] & 0xFF));
        } else {
            return false; // An unparsed entity may hide another path to an output.
        }
        return true;
    }

    private static ClockInfo resolveClock(
            int startId,
            Map<Integer, Integer> clockSources,
            Map<Integer, ClockSelector> clockSelectors,
            Map<Integer, ClockMultiplier> clockMultipliers) {
        int cur = startId;
        int selectorId = 0;
        int selectorPin = 0;
        Set<Integer> visited = new HashSet<>();
        while (cur > 0 && visited.add(cur)) {
            if (clockSources.containsKey(cur)) {
                return new ClockInfo(cur, selectorId, selectorPin);
            }
            ClockMultiplier mult = clockMultipliers.get(cur);
            if (mult != null) {
                cur = mult.sourceClockId;
                continue;
            }
            ClockSelector sel = clockSelectors.get(cur);
            if (sel != null && sel.inputClockIds.length > 0) {
                if (selectorId == 0) {
                    selectorId = sel.id;
                    selectorPin = 1;
                }
                int chosen = sel.inputClockIds[0];
                // Prefer programmable / non-zero internal clock source when selectable.
                for (int i = 0; i < sel.inputClockIds.length; i++) {
                    Integer attr = clockSources.get(sel.inputClockIds[i]);
                    if (attr != null && (attr & 0x03) != 0) {
                        chosen = sel.inputClockIds[i];
                        if (selectorId == sel.id) selectorPin = i + 1;
                        break;
                    }
                }
                cur = chosen;
                continue;
            }
            break;
        }
        return startId > 0 ? new ClockInfo(startId, selectorId, selectorPin) : null;
    }

    /**
     * Allow only a provable route: this streaming input -> one writable Feature Unit
     * -> one or more physical outputs. Never infer the live pin of a selector/mixer,
     * or use readback from one branch as evidence that another branch is attenuated.
     */
    private static FeatureUnitInfo findPlaybackFeatureUnit(
            Entity input, int controlIf, int channels, Map<Integer, Entity> entities) {
        if (input == null || input.subtype != AC_INPUT_TERMINAL
                || input.terminalType != TERMINAL_USB_STREAMING || input.channels != channels) return null;
        Entity unit = null;
        for (Entity e : entities.values()) {
            for (int source : e.sources) {
                if (source != input.id) continue;
                if (unit != null || e.subtype != AC_FEATURE_UNIT || e.channels != channels) return null;
                unit = e;
            }
        }
        if (unit == null || (!unit.hasMasterVol && unit.volumeChannels != channels)) return null;
        boolean hasSink = false;
        for (Entity e : entities.values()) {
            for (int source : e.sources) {
                if (source != unit.id) continue;
                if (e.subtype != AC_OUTPUT_TERMINAL || !physicalOutput(e.terminalType)) return null;
                hasSink = true;
            }
        }
        return hasSink ? new FeatureUnitInfo(unit.id, controlIf, channels,
                unit.hasMasterMute, unit.hasMasterVol, unit.volumeChannels == channels) : null;
    }

    private static boolean physicalOutput(int type) {
        return (type >= 0x0301 && type <= 0x0307)  // speakers and headphones
                || (type >= 0x0401 && type <= 0x0405)  // bidirectional, e.g. headset
                || (type >= 0x0601 && type <= 0x0607); // external connectors
    }

    /** Parses UAC 2.0 GET_RANGE Clock Source Sampling Frequency layout into sorted supported Hz rates. */
    static List<Integer> parseUac2ClockRange(byte[] raw) {
        if (raw == null || raw.length < 2) return Collections.emptyList();
        int numSubRanges = u16(raw, 0);
        Set<Integer> rates = new LinkedHashSet<>();
        int maxCount = Math.min(numSubRanges, (raw.length - 2) / 12);
        for (int i = 0; i < maxCount; i++) {
            int pos = 2 + i * 12;
            int min = (int) u32(raw, pos);
            int max = (int) u32(raw, pos + 4);
            int res = (int) u32(raw, pos + 8);
            if (min <= 0 || max < min) continue;
            if (res == 0 || min == max) {
                rates.add(min);
                if (max != min) rates.add(max);
            } else {
                boolean matchedStd = false;
                for (int std : STANDARD_SAMPLE_RATES) {
                    if (std >= min && std <= max && ((std - min) % res == 0)) {
                        rates.add(std);
                        matchedStd = true;
                    }
                }
                if (!matchedStd) {
                    rates.add(min);
                    if (max != min) rates.add(max);
                }
            }
        }
        List<Integer> sorted = new ArrayList<>(rates);
        Collections.sort(sorted);
        return sorted;
    }

    static int sourceBitDepth(int encoding) {
        switch (encoding) {
            case 2:  // ENCODING_PCM_16BIT
                return 16;
            case 21: // ENCODING_PCM_24BIT_PACKED
            case 4:  // ENCODING_PCM_FLOAT (24-bit source in Apple Music)
                return 24;
            case 22: // ENCODING_PCM_32BIT
                return 32;
            default:
                return 0;
        }
    }

    /**
     * Selects the best lossless AltSetting for (sampleRate, channels, sourceBitDepth).
     * Never downsamples sample rate and avoids truncating bit depth when a >= bit container exists.
     */
    static StreamingAltSetting selectBestAltSetting(
            DeviceProfile profile,
            List<Integer> probedClockRates,
            int sampleRate,
            int channels,
            int sourceBitDepth) {
        if (profile == null || sampleRate <= 0 || channels <= 0 || sourceBitDepth <= 0) return null;
        StreamingAltSetting best = null;
        int bestScore = Integer.MAX_VALUE;
        for (StreamingAltSetting alt : profile.playbackAlts) {
            if (alt.channels != channels) continue;
            if (!alt.supportsRate(sampleRate, probedClockRates)) continue;

            int containerBits = alt.bitResolution > 0 ? Math.max(alt.bitResolution, alt.subslotBytes * 8) : alt.subslotBytes * 8;
            int effBits = alt.bitResolution > 0 ? alt.bitResolution : containerBits;
            int score;
            if (effBits == sourceBitDepth) {
                score = alt.subslotBytes == 3 ? 0 : 1; // Exact bit match; prefer S24_3LE or S32_LE cleanly.
            } else if (effBits > sourceBitDepth) {
                // Wider lossless integer container (e.g., 24-bit Float source into 32-bit USB slot).
                score = 10 + (effBits - sourceBitDepth);
            } else {
                // Only fall back to narrower bit depth (e.g., 24->16) if no lossless alt exists.
                score = 100 + (sourceBitDepth - effBits);
            }
            if (alt.syncType == SYNC_ASYNC && alt.feedbackEndpointAddress != 0) score -= 0; // Keep lossless ordering primary.
            if (best == null || score < bestScore) {
                best = alt;
                bestScore = score;
            }
        }
        return best;
    }

    /** Hardware Feature Unit volume conversion in UAC signed 1/256 dB units (0x8000 == mute). */
    static final class UsbVolumeMath {
        static final int RAW_MUTE = 0x8000;

        private UsbVolumeMath() {}

        static int volumeRatioToUacRaw(float ratio, int minRaw, int maxRaw, int resRaw) {
            if (Float.isNaN(ratio) || ratio <= 0.0001f) return RAW_MUTE;
            int minSigned = (short) minRaw;
            int maxSigned = (short) maxRaw;
            if (minSigned >= maxSigned) return maxSigned;
            if (ratio >= 0.9999f) return maxSigned;

            // Gentle logarithmic dB taper down to -60 dB (or device minRaw, whichever is higher).
            double db = 40.0 * Math.log10(Math.max(1e-3, Math.min(1.0, ratio)));
            double minDb = Math.max(-60.0, minSigned / 256.0);
            double maxDb = maxSigned / 256.0;
            double clampedDb = Math.max(minDb, Math.min(maxDb, db));
            int raw = (int) Math.round(clampedDb * 256.0);
            int step = Math.max(1, resRaw & 0xFFFF);
            if (step > 1) {
                int steps = (int) Math.round((raw - minSigned) / (double) step);
                raw = minSigned + steps * step;
            }
            if (raw < minSigned) raw = minSigned;
            if (raw > maxSigned) raw = maxSigned;
            return raw;
        }

        static String uacRawToDbString(int raw) {
            if ((raw & 0xFFFF) == RAW_MUTE) return "静音";
            double db = ((short) raw) / 256.0;
            return String.format(java.util.Locale.ROOT, "%.1f dB", db);
        }
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int u24(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16);
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xFFL)
                | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16)
                | ((b[o + 3] & 0xFFL) << 24);
    }

    private static long readSizedLe(byte[] b, int o, int bytes) {
        long v = 0L;
        for (int i = 0; i < bytes; i++) v |= (b[o + i] & 0xFFL) << (i * 8);
        return v;
    }
}
