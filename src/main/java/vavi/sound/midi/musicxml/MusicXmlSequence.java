/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.sound.midi.musicxml;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sound.midi.InvalidMidiDataException;
import javax.sound.midi.MetaMessage;
import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.Sequence;
import javax.sound.midi.ShortMessage;
import javax.sound.midi.Track;
import javax.xml.bind.JAXBElement;

import org.audiveris.proxymusic.Attributes;
import org.audiveris.proxymusic.BackwardForward;
import org.audiveris.proxymusic.Backup;
import org.audiveris.proxymusic.Barline;
import org.audiveris.proxymusic.Direction;
import org.audiveris.proxymusic.DirectionType;
import org.audiveris.proxymusic.Ending;
import org.audiveris.proxymusic.Forward;
import org.audiveris.proxymusic.Instrument;
import org.audiveris.proxymusic.Key;
import org.audiveris.proxymusic.Metronome;
import org.audiveris.proxymusic.MidiInstrument;
import org.audiveris.proxymusic.Note;
import org.audiveris.proxymusic.Pitch;
import org.audiveris.proxymusic.ScoreInstrument;
import org.audiveris.proxymusic.ScorePart;
import org.audiveris.proxymusic.ScorePartwise;
import org.audiveris.proxymusic.ScoreTimewise;
import org.audiveris.proxymusic.Sound;
import org.audiveris.proxymusic.StartStop;
import org.audiveris.proxymusic.StartStopDiscontinue;
import org.audiveris.proxymusic.Tie;
import org.audiveris.proxymusic.Time;
import org.audiveris.proxymusic.Transpose;
import org.audiveris.proxymusic.Unpitched;

import static java.lang.System.getLogger;


/**
 * Converts a MusicXML score (proxymusic object model) into a MIDI sequence.
 * <p>
 * supported
 * <ul>
 *  <li>notes, rests, chords, ties, backup/forward (multiple voices/staves)</li>
 *  <li>divisions changes, transpose (sounding pitch)</li>
 *  <li>score-part midi-instrument (channel, bank, program, volume, pan, unpitched), multiple instruments in a part</li>
 *  <li>sound tempo, dynamics, midi-instrument changes, metronome mark (when no sound tempo)</li>
 *  <li>repeats (w/ times) and endings (voltas)</li>
 *  <li>time and key signatures, title as meta events</li>
 * </ul>
 * not supported: grace notes and cue notes (not played), D.C./D.S./coda/fine jumps, ornaments, articulations.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-02 nsano initial version <br>
 */
public class MusicXmlSequence {

    private static final Logger logger = getLogger(MusicXmlSequence.class.getName());

    /** ticks per quarter note */
    public static final int RESOLUTION = 480;

    /** default velocity, about mf */
    private static final int DEFAULT_VELOCITY = 80;

    /** MusicXML dynamics 100 means forte, velocity 90 */
    private static final double FORTE_VELOCITY = 90;

    /** the general midi percussion channel (0 origin) */
    private static final int DRUM_CHANNEL = 9;

    /** safety for broken repeat structures */
    private static final int MAX_REPEAT_EXPANSION = 32;

    private static final int[] STEP_SEMITONES = {9, 11, 0, 2, 4, 5, 7}; // A B C D E F G

    private final ScorePartwise score;

    public MusicXmlSequence(ScorePartwise score) {
        this.score = score;
    }

    /** a timewise score into partwise one, by just rearranging measures. */
    public static ScorePartwise toPartwise(ScoreTimewise timewise) {
        ScorePartwise partwise = new ScorePartwise();
        partwise.setWork(timewise.getWork());
        partwise.setMovementNumber(timewise.getMovementNumber());
        partwise.setMovementTitle(timewise.getMovementTitle());
        partwise.setIdentification(timewise.getIdentification());
        partwise.setDefaults(timewise.getDefaults());
        partwise.getCredit().addAll(timewise.getCredit());
        partwise.setPartList(timewise.getPartList());
        partwise.setVersion(timewise.getVersion());

        Map<Object, ScorePartwise.Part> parts = new LinkedHashMap<>();
        for (ScoreTimewise.Measure tm : timewise.getMeasure()) {
            for (ScoreTimewise.Measure.Part tp : tm.getPart()) {
                ScorePartwise.Part part = parts.computeIfAbsent(tp.getId(), id -> {
                    ScorePartwise.Part p = new ScorePartwise.Part();
                    p.setId(id);
                    return p;
                });
                ScorePartwise.Part.Measure measure = new ScorePartwise.Part.Measure();
                measure.setNumber(tm.getNumber());
                measure.setText(tm.getText());
                measure.setImplicit(tm.getImplicit());
                measure.setNonControlling(tm.getNonControlling());
                measure.setWidth(tm.getWidth());
                measure.setId(tm.getId());
                measure.getNoteOrBackupOrForward().addAll(tp.getNoteOrBackupOrForward());
                part.getMeasure().add(measure);
            }
        }
        partwise.getPart().addAll(parts.values());
        return partwise;
    }

    /** midi settings for a score-instrument */
    private static class Channel {
        int channel = -1;
        int bank = -1;
        int program = -1;
        int unpitched = -1;
        double volume = -1;
        double pan = Double.NaN;

        void apply(MidiInstrument mi) {
            if (mi.getMidiChannel() != null) channel = mi.getMidiChannel() - 1;
            if (mi.getMidiBank() != null) bank = mi.getMidiBank() - 1;
            if (mi.getMidiProgram() != null) program = mi.getMidiProgram() - 1;
            if (mi.getMidiUnpitched() != null) unpitched = mi.getMidiUnpitched() - 1;
            if (mi.getVolume() != null) volume = mi.getVolume().doubleValue();
            if (mi.getPan() != null) pan = mi.getPan().doubleValue();
        }
    }

    /** a sounding note being tied */
    private record OpenNote(int channel, int key, int velocity, long on, long off) {}

    /** a part's state while converting */
    private static class PartState {
        final ScorePartwise.Part part;
        final List<MidiEvent> events = new ArrayList<>();
        /** score-instrument (or null for the part default) to midi settings */
        final Map<Object, Channel> channels = new LinkedHashMap<>();
        final Channel defaultChannel;
        BigDecimal divisions = BigDecimal.ONE;
        int transpose;
        int velocity = DEFAULT_VELOCITY;
        /** (channel << 7 | key) to tied note */
        final Map<Integer, OpenNote> open = new HashMap<>();
        /** position in a measure in quarters */
        double pos;
        /** the furthest position in a measure in quarters */
        double max;
        /** the last non chord note start in quarters */
        double lastStart;
        long measureTick;

        PartState(ScorePartwise.Part part, ScorePart scorePart) {
            this.part = part;
            Channel first = null;
            if (scorePart != null) {
                for (ScoreInstrument si : scorePart.getScoreInstrument()) {
                    channels.put(si, new Channel());
                }
                for (Object o : scorePart.getMidiDeviceAndMidiInstrument()) {
                    if (o instanceof MidiInstrument mi) {
                        channels.computeIfAbsent(mi.getId() != null ? mi.getId() : scorePart, k -> new Channel()).apply(mi);
                    }
                }
            }
            for (Channel c : channels.values()) {
                if (first == null) first = c;
            }
            defaultChannel = first != null ? first : new Channel();
            if (channels.isEmpty()) channels.put(scorePart, defaultChannel);
        }

        Channel channelOf(Note note) {
            for (Instrument instrument : note.getInstrument()) {
                Channel c = channels.get(instrument.getId());
                if (c != null) return c;
            }
            return defaultChannel;
        }

        long tick(double quarters) {
            return measureTick + Math.round(quarters * RESOLUTION);
        }

        double quarters(BigDecimal duration) {
            return duration == null ? 0 : duration.doubleValue() / divisions.doubleValue();
        }

        void advance(double quarters) {
            pos += quarters;
            if (pos < 0) pos = 0;
            if (pos > max) max = pos;
        }
    }

    private final List<MidiEvent> conductor = new ArrayList<>();

    /** whether tempo was given by a sound element at a tick, in order to ignore metronome marks there */
    private final Set<Long> soundTempoTicks = new HashSet<>();

    /** for conductor events, only the first part's are used */
    private PartState conductorPart;

    /** converts */
    public Sequence toMidiSequence() throws InvalidMidiDataException {
        Map<String, ScorePart> scoreParts = new HashMap<>();
        if (score.getPartList() != null) {
            for (Object o : score.getPartList().getPartGroupOrScorePart()) {
                if (o instanceof ScorePart sp) {
                    scoreParts.put(sp.getId(), sp);
                }
            }
        }

        List<PartState> parts = new ArrayList<>();
        for (ScorePartwise.Part part : score.getPart()) {
            ScorePart sp = part.getId() instanceof ScorePart p ? p : scoreParts.get(String.valueOf(part.getId()));
            parts.add(new PartState(part, sp));
        }
        if (parts.isEmpty()) {
            throw new InvalidMidiDataException("no part");
        }
        assignChannels(parts);
        conductorPart = parts.getFirst();

        String title = score.getMovementTitle();
        if (title == null && score.getWork() != null) title = score.getWork().getWorkTitle();
        if (title != null) conductor.add(meta(0x03, title.getBytes(StandardCharsets.UTF_8), 0));

        for (PartState ps : parts) {
            setup(ps);
        }

        // play
        List<Integer> order = playOrder(conductorPart.part.getMeasure());
logger.log(Level.DEBUG, "measures: " + conductorPart.part.getMeasure().size() + ", played: " + order.size());
        long tick = 0;
        for (int index : order) {
            double length = 0;
            for (PartState ps : parts) {
                if (index >= ps.part.getMeasure().size()) continue;
                ps.measureTick = tick;
                ps.pos = 0;
                ps.max = 0;
                ps.lastStart = 0;
                processMeasure(ps, ps.part.getMeasure().get(index));
                length = Math.max(length, ps.max);
            }
            tick += Math.round(length * RESOLUTION);
        }
        for (PartState ps : parts) {
            for (OpenNote n : List.copyOf(ps.open.values())) {
                emit(ps, n);
            }
            ps.open.clear();
        }

        // build
        Sequence sequence = new Sequence(Sequence.PPQ, RESOLUTION);
        addAll(sequence.createTrack(), conductor);
        for (PartState ps : parts) {
            Track track = sequence.createTrack();
            if (ps.part.getId() instanceof ScorePart sp && sp.getPartName() != null && sp.getPartName().getValue() != null) {
                track.add(meta(0x03, sp.getPartName().getValue().getBytes(StandardCharsets.UTF_8), 0));
            }
            addAll(track, ps.events);
        }
        return sequence;
    }

    /** sorted by tick, note offs come first at the same tick */
    private static void addAll(Track track, List<MidiEvent> events) {
        events.sort(Comparator.comparingLong(MidiEvent::getTick).thenComparingInt(MusicXmlSequence::priority));
        for (MidiEvent event : events) {
            track.add(event);
        }
    }

    private static int priority(MidiEvent event) {
        MidiMessage m = event.getMessage();
        if (m instanceof MetaMessage) return 0;
        if (m instanceof ShortMessage sm) {
            return switch (sm.getCommand()) {
                case ShortMessage.NOTE_OFF -> 1;
                case ShortMessage.NOTE_ON -> sm.getData2() == 0 ? 1 : 3;
                default -> 2;
            };
        }
        return 2;
    }

    /** assigns channels not specified, skipping the drum channel */
    private static void assignChannels(List<PartState> parts) {
        BitSet used = new BitSet(16);
        for (PartState ps : parts) {
            for (Channel c : ps.channels.values()) {
                if (c.channel >= 0) used.set(c.channel);
            }
        }
        int next = 0;
        for (PartState ps : parts) {
            for (Channel c : ps.channels.values()) {
                if (c.channel >= 0) continue;
                if (c.unpitched >= 0) {
                    c.channel = DRUM_CHANNEL;
                    continue;
                }
                while (next < 16 && (next == DRUM_CHANNEL || used.get(next))) next++;
                if (next < 16) {
                    c.channel = next;
                    used.set(next);
                } else {
                    c.channel = 0; // run out, shared
logger.log(Level.DEBUG, "channels run out: " + ps.part.getId());
                }
            }
        }
    }

    /** initial program changes etc. */
    private void setup(PartState ps) throws InvalidMidiDataException {
        Set<Integer> done = new HashSet<>();
        for (Channel c : ps.channels.values()) {
            if (!done.add(c.channel)) continue;
            programChange(ps, c, 0);
            if (c.volume >= 0) {
                ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 7, clamp((int) Math.round(c.volume * 127 / 100), 0, 127), 0));
            }
            if (!Double.isNaN(c.pan)) {
                ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 10, pan(c.pan), 0));
            }
        }
    }

    private static void programChange(PartState ps, Channel c, long tick) throws InvalidMidiDataException {
        if (c.bank >= 0) {
            ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 0, (c.bank >> 7) & 0x7f, tick));
            ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 32, c.bank & 0x7f, tick));
        }
        if (c.program >= 0) {
            ps.events.add(shortMessage(ShortMessage.PROGRAM_CHANGE, c.channel, c.program & 0x7f, 0, tick));
        }
    }

    /** MusicXML pan is -90 (left) .. 90 (right), and up to 180 behind */
    private static int pan(double degree) {
        if (degree > 90) degree = 180 - degree;
        if (degree < -90) degree = -180 - degree;
        return clamp((int) Math.round(64 + degree * 63 / 90), 0, 127);
    }

    private void processMeasure(PartState ps, ScorePartwise.Part.Measure measure) throws InvalidMidiDataException {
        for (Object o : measure.getNoteOrBackupOrForward()) {
            switch (o) {
                case Note note -> processNote(ps, note);
                case Backup backup -> ps.advance(-ps.quarters(backup.getDuration()));
                case Forward forward -> ps.advance(ps.quarters(forward.getDuration()));
                case Attributes attributes -> processAttributes(ps, attributes);
                case Direction direction -> processDirection(ps, direction);
                case Sound sound -> processSound(ps, sound, ps.tick(ps.pos));
                default -> {}
            }
        }
    }

    private void processAttributes(PartState ps, Attributes attributes) throws InvalidMidiDataException {
        if (attributes.getDivisions() != null && attributes.getDivisions().signum() > 0) {
            ps.divisions = attributes.getDivisions();
        }
        if (!attributes.getTranspose().isEmpty()) {
            Transpose t = attributes.getTranspose().getFirst();
            int semitones = t.getChromatic() != null ? t.getChromatic().intValue() : 0;
            if (t.getOctaveChange() != null) semitones += 12 * t.getOctaveChange().intValue();
            ps.transpose = semitones;
        }
        if (ps != conductorPart) return;
        long tick = ps.tick(ps.pos);
        if (!attributes.getTime().isEmpty()) {
            Time time = attributes.getTime().getFirst();
            int beats = 0, beatType = 0;
            for (JAXBElement<String> e : time.getTimeSignature()) {
                switch (e.getName().getLocalPart()) {
                    case "beats" -> { if (beats == 0) beats = sum(e.getValue()); }
                    case "beat-type" -> { if (beatType == 0) beatType = sum(e.getValue()); }
                }
            }
            if (beats > 0 && beatType > 0 && Integer.bitCount(beatType) == 1) {
                byte[] data = {(byte) beats, (byte) Integer.numberOfTrailingZeros(beatType), 24, 8};
                conductor.add(meta(0x58, data, tick));
            }
        }
        if (!attributes.getKey().isEmpty()) {
            Key key = attributes.getKey().getFirst();
            if (key.getFifths() != null) {
                int fifths = clamp(key.getFifths().intValue(), -7, 7);
                byte minor = (byte) ("minor".equals(key.getMode()) ? 1 : 0);
                conductor.add(meta(0x59, new byte[] {(byte) fifths, minor}, tick));
            }
        }
    }

    /** "3+2" -> 5 */
    private static int sum(String value) {
        int sum = 0;
        for (String s : value.split("\\+")) {
            try {
                sum += Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return sum;
    }

    private void processDirection(PartState ps, Direction direction) throws InvalidMidiDataException {
        double offset = direction.getOffset() != null ? ps.quarters(direction.getOffset().getValue()) : 0;
        long tick = ps.tick(Math.max(0, ps.pos + offset));
        if (direction.getSound() != null) {
            processSound(ps, direction.getSound(), tick);
        }
        if (ps != conductorPart || soundTempoTicks.contains(tick)) return;
        for (DirectionType dt : direction.getDirectionType()) {
            double bpm = metronome(dt.getMetronome());
            if (bpm > 0) {
                conductor.add(tempo(bpm, tick));
            }
        }
    }

    /** @return quarter notes per minute, or 0 when not available */
    private static double metronome(Metronome metronome) {
        if (metronome == null || metronome.getPerMinute() == null) return 0;
        double perMinute;
        try {
            perMinute = Double.parseDouble(metronome.getPerMinute().getValue().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
        double unit = 0;
        double dot = 0.5;
        for (Object o : metronome.getBeatUnit()) {
            if (o instanceof JAXBElement<?> e) {
                switch (e.getName().getLocalPart()) {
                    case "beat-unit" -> {
                        if (unit != 0) return perMinute * unit; // 2nd beat unit of "q = h"
                        unit = switch (String.valueOf(e.getValue())) {
                            case "maxima" -> 32; case "long" -> 16; case "breve" -> 8;
                            case "whole" -> 4; case "half" -> 2; case "quarter" -> 1;
                            case "eighth" -> 0.5; case "16th" -> 0.25; case "32nd" -> 0.125;
                            case "64th" -> 0.0625;
                            default -> 0;
                        };
                        dot = unit / 2;
                    }
                    case "beat-unit-dot" -> { unit += dot; dot /= 2; }
                }
            }
        }
        return perMinute * unit;
    }

    private void processSound(PartState ps, Sound sound, long tick) throws InvalidMidiDataException {
        if (sound.getTempo() != null && sound.getTempo().signum() > 0) {
            soundTempoTicks.add(tick);
            conductor.add(tempo(sound.getTempo().doubleValue(), tick));
        }
        if (sound.getDynamics() != null) {
            ps.velocity = velocity(sound.getDynamics());
        }
        for (Object o : sound.getInstrumentChangeAndMidiDeviceAndMidiInstrument()) {
            if (o instanceof MidiInstrument mi) {
                Channel c = mi.getId() != null ? ps.channels.get(mi.getId()) : ps.defaultChannel;
                if (c == null) continue;
                int channel = c.channel;
                c.apply(mi);
                c.channel = channel; // don't move notes being played
                programChange(ps, c, tick);
                if (mi.getVolume() != null) {
                    ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 7, clamp((int) Math.round(c.volume * 127 / 100), 0, 127), tick));
                }
                if (mi.getPan() != null) {
                    ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 10, pan(c.pan), tick));
                }
            }
        }
        if (sound.getDamperPedal() != null) {
            Channel c = ps.defaultChannel;
            int value = "yes".equals(sound.getDamperPedal()) ? 127 : "no".equals(sound.getDamperPedal()) ? 0 : parsePercent(sound.getDamperPedal());
            if (value >= 0) ps.events.add(shortMessage(ShortMessage.CONTROL_CHANGE, c.channel, 64, value, tick));
        }
    }

    /** @return -1 when failed */
    private static int parsePercent(String value) {
        try {
            return clamp((int) Math.round(Double.parseDouble(value) * 127 / 100), 0, 127);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int velocity(BigDecimal dynamics) {
        return clamp((int) Math.round(dynamics.doubleValue() * FORTE_VELOCITY / 100), 1, 127);
    }

    private void processNote(PartState ps, Note note) throws InvalidMidiDataException {
        if (note.getGrace() != null || note.getCue() != null) {
            return; // no duration
        }
        double duration = ps.quarters(note.getDuration());
        double start;
        if (note.getChord() != null) {
            start = ps.lastStart;
        } else {
            start = ps.pos;
            ps.lastStart = start;
            ps.advance(duration);
        }
        if (note.getRest() != null) {
            return;
        }
        Channel c = ps.channelOf(note);
        int key = key(ps, c, note);
        if (key < 0) {
            return;
        }
        int velocity = note.getDynamics() != null ? velocity(note.getDynamics()) : ps.velocity;
        long on = ps.tick(start);
        long off = ps.tick(start + duration);
        if (off <= on) return;

        boolean tieStart = false, tieStop = false;
        for (Tie tie : note.getTie()) {
            if (tie.getType() == StartStop.START) tieStart = true;
            if (tie.getType() == StartStop.STOP) tieStop = true;
        }

        int id = c.channel << 7 | key;
        OpenNote previous = ps.open.remove(id);
        OpenNote current;
        if (previous != null && tieStop && Math.abs(previous.off - on) <= 1) {
            current = new OpenNote(previous.channel, key, previous.velocity, previous.on, off);
        } else {
            if (previous != null) emit(ps, previous); // tie broken
            current = new OpenNote(c.channel, key, velocity, on, off);
        }
        if (tieStart) {
            ps.open.put(id, current);
        } else {
            emit(ps, current);
        }
    }

    /** @return midi key, -1 when no pitch */
    private static int key(PartState ps, Channel c, Note note) {
        Pitch pitch = note.getPitch();
        if (pitch != null) {
            int alter = pitch.getAlter() != null ? (int) Math.round(pitch.getAlter().doubleValue()) : 0;
            int key = (pitch.getOctave() + 1) * 12 + STEP_SEMITONES[pitch.getStep().ordinal()] + alter + ps.transpose;
            return key >= 0 && key < 128 ? key : -1;
        }
        Unpitched unpitched = note.getUnpitched();
        if (unpitched != null) {
            if (c.unpitched >= 0) return c.unpitched;
            if (unpitched.getDisplayStep() != null && unpitched.getDisplayOctave() != null) {
                int key = (unpitched.getDisplayOctave() + 1) * 12 + STEP_SEMITONES[unpitched.getDisplayStep().ordinal()];
                return key >= 0 && key < 128 ? key : -1;
            }
        }
        return -1;
    }

    private static void emit(PartState ps, OpenNote n) throws InvalidMidiDataException {
        ps.events.add(shortMessage(ShortMessage.NOTE_ON, n.channel, n.key, n.velocity, n.on));
        ps.events.add(shortMessage(ShortMessage.NOTE_OFF, n.channel, n.key, 0, n.off));
    }

    /**
     * expands repeats and endings into a list of measure indices.
     * @param measures the first part's measures, barlines are assumed to be the same for all parts
     */
    static List<Integer> playOrder(List<ScorePartwise.Part.Measure> measures) {
        int n = measures.size();
        List<Integer> order = new ArrayList<>();
        Map<Integer, Integer> played = new HashMap<>(); // backward repeat measure index -> times played
        int repeatStart = 0;
        int pass = 1;
        boolean inEnding = false;
        boolean jumped = false;
        int i = 0;
        while (i < n && order.size() < n * MAX_REPEAT_EXPANSION) {
            Barline left = null, right = null;
            for (Object o : measures.get(i).getNoteOrBackupOrForward()) {
                if (o instanceof Barline b) {
                    if (b.getLocation() == null || b.getLocation() == org.audiveris.proxymusic.RightLeftMiddle.RIGHT) {
                        right = b;
                    } else if (b.getLocation() == org.audiveris.proxymusic.RightLeftMiddle.LEFT) {
                        left = b;
                    }
                }
            }

            // endings
            Ending ending = endingStart(left, right);
            if (ending != null) {
                inEnding = true;
                if (!endingNumbers(ending.getNumber()).contains(pass)) {
                    // skip until the ending finishes
                    int from = i;
                    int j = i;
                    while (j < n && !isEndingEnd(measures.get(j))) j++;
                    int to = j;
                    // a repeat in a skipped ending is finished
                    if (played.keySet().removeIf(k -> k >= from && k <= to)) {
                        repeatStart = to + 1;
                    }
                    i = j + 1;
                    inEnding = false;
                    jumped = false;
                    continue;
                }
            } else if (!inEnding && !jumped && played.isEmpty()) {
                // a normal measure after a repeat is completed
                pass = 1;
            }

            // forward repeat
            if (left != null && left.getRepeat() != null && left.getRepeat().getDirection() == BackwardForward.FORWARD && !jumped) {
                repeatStart = i;
                pass = 1;
            }
            jumped = false;

            order.add(i);

            if (isEndingEnd(measures.get(i))) inEnding = false;

            // backward repeat
            if (right != null && right.getRepeat() != null && right.getRepeat().getDirection() == BackwardForward.BACKWARD) {
                BigInteger t = right.getRepeat().getTimes();
                int times = t != null ? t.intValue() : 2;
                int count = played.getOrDefault(i, 1);
                if (count < times) {
                    played.put(i, count + 1);
                    pass = count + 1;
                    i = repeatStart;
                    jumped = true;
                    inEnding = false;
                    continue;
                } else {
                    played.remove(i);
                    repeatStart = i + 1;
                }
            }
            i++;
        }
        return order;
    }

    private static Ending endingStart(Barline left, Barline right) {
        if (left != null && left.getEnding() != null && left.getEnding().getType() == StartStopDiscontinue.START) {
            return left.getEnding();
        }
        // some writers put both start and stop on the right
        if (right != null && right.getEnding() != null && right.getEnding().getType() == StartStopDiscontinue.START) {
            return right.getEnding();
        }
        return null;
    }

    private static boolean isEndingEnd(ScorePartwise.Part.Measure measure) {
        for (Object o : measure.getNoteOrBackupOrForward()) {
            if (o instanceof Barline b && b.getEnding() != null && b.getEnding().getType() != StartStopDiscontinue.START) {
                return true;
            }
        }
        return false;
    }

    /** "1, 2" or "1 2" or "1." */
    private static Set<Integer> endingNumbers(String numbers) {
        Set<Integer> result = new HashSet<>();
        if (numbers == null) return result;
        for (String s : numbers.split("[,\\s]+")) {
            s = s.replaceAll("\\D", "");
            if (!s.isEmpty()) result.add(Integer.parseInt(s));
        }
        return result;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static MidiEvent tempo(double bpm, long tick) throws InvalidMidiDataException {
        int mpq = (int) Math.round(60_000_000d / bpm);
        return meta(0x51, new byte[] {(byte) (mpq >> 16), (byte) (mpq >> 8), (byte) mpq}, tick);
    }

    private static MidiEvent meta(int type, byte[] data, long tick) throws InvalidMidiDataException {
        return new MidiEvent(new MetaMessage(type, data, data.length), tick);
    }

    private static MidiEvent shortMessage(int command, int channel, int data1, int data2, long tick) throws InvalidMidiDataException {
        return new MidiEvent(new ShortMessage(command, channel, data1, data2), tick);
    }
}
