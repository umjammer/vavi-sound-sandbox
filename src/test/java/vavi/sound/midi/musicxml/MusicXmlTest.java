/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.sound.midi.musicxml;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sound.midi.InvalidMidiDataException;
import javax.sound.midi.MetaMessage;
import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiFileFormat;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.Sequencer;
import javax.sound.midi.ShortMessage;
import javax.sound.midi.Synthesizer;
import javax.sound.midi.Track;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIf;
import vavi.util.Debug;
import vavi.util.properties.annotation.Property;
import vavi.util.properties.annotation.PropsEntity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static vavi.sound.midi.MidiUtil.volume;


/**
 * MusicXmlTest.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-02 nsano initial version <br>
 */
@PropsEntity(url = "file:local.properties")
class MusicXmlTest {

    static boolean localPropertiesExists() {
        return Files.exists(Paths.get("local.properties"));
    }

    static {
        System.setProperty("javax.sound.midi.Synthesizer", "#Gervill");
    }

    static boolean onIde = System.getProperty("vavi.test", "").equals("ide");
    static long time = onIde ? 1000 * 1000 : 10 * 1000;

    @Property(name = "vavi.test.volume.midi")
    float midiVolume = 0.2f;

    @Property(name = "musicxml")
    String musicxml = "src/test/resources/musicxml/test.musicxml";

    static final Path partwise = Paths.get("src/test/resources/musicxml/test.musicxml");
    static final Path timewise = Paths.get("src/test/resources/musicxml/timewise.musicxml");
    static final Path metronome = Paths.get("src/test/resources/musicxml/metronome.musicxml");

    /** note on (velocity > 0) as {tick, channel, key, offTick} */
    static List<long[]> notes(Track track) {
        List<long[]> result = new ArrayList<>();
        for (int i = 0; i < track.size(); i++) {
            MidiEvent e = track.get(i);
            if (e.getMessage() instanceof ShortMessage sm && sm.getCommand() == ShortMessage.NOTE_ON && sm.getData2() > 0) {
                long off = -1;
                for (int j = i + 1; j < track.size(); j++) {
                    MidiEvent f = track.get(j);
                    if (f.getMessage() instanceof ShortMessage o && o.getChannel() == sm.getChannel() && o.getData1() == sm.getData1() &&
                            (o.getCommand() == ShortMessage.NOTE_OFF || (o.getCommand() == ShortMessage.NOTE_ON && o.getData2() == 0))) {
                        off = f.getTick();
                        break;
                    }
                }
                result.add(new long[] {e.getTick(), sm.getChannel(), sm.getData1(), off});
            }
        }
        return result;
    }

    @Test
    void testPartwise() throws Exception {
        Sequence sequence = MidiSystem.getSequence(partwise.toFile());
        assertEquals(Sequence.PPQ, sequence.getDivisionType());
        assertEquals(MusicXmlSequence.RESOLUTION, sequence.getResolution());
        assertEquals(3, sequence.getTracks().length);

        int q = MusicXmlSequence.RESOLUTION, m = q * 4;

        // M1 |: M2 [1. :| M3 [2. -> M1 M2 M1 M3
        List<long[]> piano = notes(sequence.getTracks()[1]);
piano.forEach(n -> Debug.printf("%d ch%d %d - %d", n[0], n[1], n[2], n[3]));
        long[][] expected = {
                // pass 1
                {0, 0, 60, q},               // C4
                {0, 0, 48, m},               // C3 whole (2nd voice)
                {q, 0, 62, 2 * q},           // D4
                {2 * q, 0, 64, m + q},       // E4 tied over the barline
                {m + q, 0, 66, m + 2 * q},   // F#4
                // pass 2
                {2 * m, 0, 60, 2 * m + q},
                {2 * m, 0, 48, 3 * m},
                {2 * m + q, 0, 62, 2 * m + 2 * q},
                {2 * m + 2 * q, 0, 64, 3 * m}, // tie into the 1st ending which is skipped
                // 2nd ending
                {3 * m, 0, 60, 4 * m},
                {3 * m, 0, 64, 4 * m},
                {3 * m, 0, 67, 4 * m},
        };
        assertEquals(expected.length, piano.size());
        for (int i = 0; i < expected.length; i++) {
            assertArrayEquals(expected[i], piano.get(i), "note " + i);
        }

        List<long[]> drums = notes(sequence.getTracks()[2]);
        assertEquals(8, drums.size());
        for (long[] n : drums) {
            assertEquals(9, n[1]);
            assertEquals(36, n[2]);
        }
        assertEquals(2 * m + 3 * q, drums.getLast()[0]);

        // tempo 100
        Track conductor = sequence.getTracks()[0];
        int tempos = 0;
        for (int i = 0; i < conductor.size(); i++) {
            if (conductor.get(i).getMessage() instanceof MetaMessage mm && mm.getType() == 0x51) {
                byte[] d = mm.getData();
                assertEquals(600000, (d[0] & 0xff) << 16 | (d[1] & 0xff) << 8 | (d[2] & 0xff));
                tempos++;
            }
        }
        assertEquals(2, tempos); // repeated
    }

    @Test
    void testTimewise() throws Exception {
        Sequence sequence = MidiSystem.getSequence(timewise.toFile());
        assertEquals(3, sequence.getTracks().length);
        int q = MusicXmlSequence.RESOLUTION;

        List<long[]> flute = notes(sequence.getTracks()[1]);
        assertEquals(3, flute.size());
        assertArrayEquals(new long[] {0, 0, 69, q}, flute.get(0));
        assertArrayEquals(new long[] {q, 0, 70, 2 * q}, flute.get(1));
        assertArrayEquals(new long[] {2 * q, 0, 72, 4 * q}, flute.get(2));

        // transposed to concert pitch, own channel
        List<long[]> clarinet = notes(sequence.getTracks()[2]);
        assertEquals(1, clarinet.size());
        assertArrayEquals(new long[] {0, 1, 72, 2 * q}, clarinet.getFirst());
    }

    @Test
    void testMetronome() throws Exception {
        Sequence sequence = MidiSystem.getSequence(metronome.toFile());
        assertEquals(2, sequence.getTracks().length);
        assertEquals(4, notes(sequence.getTracks()[1]).size());

        // metronome marks without sound tempo; quarter notes per minute
        List<long[]> tempos = new ArrayList<>();
        Track conductor = sequence.getTracks()[0];
        for (int i = 0; i < conductor.size(); i++) {
            if (conductor.get(i).getMessage() instanceof MetaMessage mm && mm.getType() == 0x51) {
                byte[] d = mm.getData();
                tempos.add(new long[] {conductor.get(i).getTick(), (d[0] & 0xff) << 16 | (d[1] & 0xff) << 8 | (d[2] & 0xff)});
            }
        }
        int m = 4 * MusicXmlSequence.RESOLUTION;
        assertArrayEquals(new long[] {0, 714286}, tempos.get(0), "quarter = 84");
        assertArrayEquals(new long[] {m, 666667}, tempos.get(1), "dotted quarter = 60");
        assertArrayEquals(new long[] {2 * m, 1142857}, tempos.get(2), "double dotted eighth = 60");
        assertEquals(3, tempos.size(), "no tempo for metric modulation w/o beat-unit");
    }

    @Test
    void testMxl() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            byte[] mimetype = "application/vnd.recordare.musicxml".getBytes(StandardCharsets.US_ASCII);
            // real world writers don't always put mimetype and container first
            zos.putNextEntry(new ZipEntry("score/test.musicxml"));
            zos.write(Files.readAllBytes(partwise));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("mimetype"));
            zos.write(mimetype);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("META-INF/container.xml"));
            zos.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container><rootfiles><rootfile full-path="score/test.musicxml" media-type="application/vnd.recordare.musicxml+xml"/></rootfiles></container>
                    """.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        Sequence expected = MidiSystem.getSequence(partwise.toFile());
        Sequence actual = MidiSystem.getSequence(new ByteArrayInputStream(baos.toByteArray()));
        assertEquals(expected.getTickLength(), actual.getTickLength());
        assertEquals(notes(expected.getTracks()[1]).size(), notes(actual.getTracks()[1]).size());
    }

    @Test
    void testFileFormat() throws Exception {
        MidiFileFormat format = MidiSystem.getMidiFileFormat(partwise.toFile());
        assertEquals(1, format.getType());
        assertEquals(MusicXmlSequence.RESOLUTION, format.getResolution());
    }

    @Test
    void testNotMusicXml() throws Exception {
        // other xml
        byte[] xml = "<?xml version=\"1.0\"?><!-- <score-partwise> --><html><body/></html>".getBytes(StandardCharsets.UTF_8);
        InputStream is = new BufferedInputStream(new ByteArrayInputStream(xml));
        assertThrows(InvalidMidiDataException.class, () -> new MusicXmlMidiFileReader().getSequence(is));
        // stream is reset for other readers
        assertArrayEquals(xml, is.readAllBytes());

        // other zip
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zos.write(xml);
            zos.closeEntry();
        }
        byte[] zip = baos.toByteArray();
        InputStream zis = new BufferedInputStream(new ByteArrayInputStream(zip));
        assertThrows(InvalidMidiDataException.class, () -> new MusicXmlMidiFileReader().getSequence(zis));
        assertArrayEquals(zip, zis.readAllBytes());

        // standard midi file still works through MidiSystem
        Sequence sequence = MidiSystem.getSequence(Paths.get("src/test/resources/test.mid").toFile());
        assertInstanceOf(Sequence.class, sequence);
    }

    @Test
    @EnabledIf("localPropertiesExists")
    @DisabledIfEnvironmentVariable(named = "GITHUB_WORKFLOW", matches = ".*")
    void testPlay() throws Exception {
        PropsEntity.Util.bind(this);

        Sequence sequence = MidiSystem.getSequence(Paths.get(musicxml).toFile());

        Synthesizer synthesizer = MidiSystem.getSynthesizer();
Debug.println(synthesizer.getClass().getName());
        synthesizer.open();
        Sequencer sequencer = MidiSystem.getSequencer(false);
        sequencer.open();
        sequencer.getTransmitter().setReceiver(synthesizer.getReceiver());
        volume(synthesizer.getReceiver(), midiVolume);

        CountDownLatch cdl = new CountDownLatch(1);
        sequencer.addMetaEventListener(meta -> {
            if (meta.getType() == 0x2f) cdl.countDown();
        });
        sequencer.setSequence(sequence);
        sequencer.start();
        if (!onIde) {
            Thread.sleep(time);
            sequencer.stop();
        } else {
            cdl.await();
        }
        sequencer.close();
        synthesizer.close();
    }
}
