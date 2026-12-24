/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package audiounit;

import java.io.File;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import org.rococoa.Foundation;
import org.rococoa.ID;
import org.rococoa.ObjCBlocks.BlockLiteral;
import org.rococoa.ObjCObjectByReference;
import org.rococoa.Rococoa;
import org.rococoa.cocoa.appkit.NSViewController;
import org.rococoa.cocoa.appkit.NSWindow;
import org.rococoa.cocoa.foundation.NSError;
import vavi.util.ByteUtil;
import vavix.rococoa.avfoundation.AUAudioUnit;
import vavix.rococoa.avfoundation.AVAudioEngine;
import vavix.rococoa.avfoundation.AVAudioFile;
import vavix.rococoa.avfoundation.AVAudioFormat;
import vavix.rococoa.avfoundation.AVAudioMixerNode;
import vavix.rococoa.avfoundation.AVAudioPCMBuffer;
import vavix.rococoa.avfoundation.AVAudioPlayerNode;
import vavix.rococoa.avfoundation.AVAudioUnit;
import vavix.rococoa.avfoundation.AVAudioUnitComponent;
import vavix.rococoa.avfoundation.AVAudioUnitComponentManager;
import vavix.rococoa.avfoundation.AVFoundation;
import vavix.rococoa.avfoundation.AudioComponentDescription;
import vavix.rococoa.avfoundation.AudioToolbox;
import vavix.rococoa.avfoundation.AudioUnitParameterInfo;

import static java.lang.System.getLogger;
import static org.rococoa.ObjCBlocks.block;


/**
 * Hosts one AudioUnit at a time in an {@link AVAudioEngine}, no gui toolkit involved except for the
 * audio unit's own panel.
 * <p>
 * graph: instruments, generators: {@code au -> mainMixerNode},
 * effects: {@code AVAudioPlayerNode -> AVAudioMixerNode -> au -> mainMixerNode}, the player loops
 * the test sound, and the mixer in between converts it to what the audio unit takes.
 * <p>
 * Not thread safe, except for {@link #sendMidi}, {@link #getValue}, {@link #setValue}: call
 * the others from one thread, which must be neither the event dispatch thread nor the main thread,
 * because they wait for the main thread.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-24 nsano initial version <br>
 */
public class AudioUnitHost {

    private static final Logger logger = getLogger(AudioUnitHost.class.getName());

    static {
        AVFoundation.instance.toString(); // to make sure library is loaded
    }

    /** the kinds of audio unit this host knows how to wire up */
    public enum Kind {
        Instrument("aumu"),
        Effect("aufx"),
        MusicEffect("aumf"),
        Generator("augn");

        final int type;

        Kind(String type) {
            this.type = fourCC(type);
        }

        boolean takesAudio() {
            return this == Effect || this == MusicEffect;
        }

        boolean takesMidi() {
            return this == Instrument || this == MusicEffect;
        }
    }

    /** an installed audio unit */
    public record Entry(Kind kind, String manufacturer, String name, String version, AVAudioUnitComponent component) {

        AudioComponentDescription description() {
            return component.audioComponentDescription();
        }

        /** {@code type:manufacturer:subtype}, the same notation as {@code RococoaSourceDataLine} uses */
        public String spec() {
            AudioComponentDescription d = description();
            return fourCC(d.componentType) + ":" + fourCC(d.componentManufacturer) + ":" + fourCC(d.componentSubType);
        }

        @Override
        public String toString() {
            return manufacturer + ": " + name;
        }
    }

    private static final double SAMPLE_RATE = 44100;

    /** a test sound is held in memory, so there must be an end to it */
    private static final int MAX_SOUND_SECONDS = 600;

    /** how long an audio unit may take to come up with its panel */
    private static final int PANEL_TIMEOUT_SECONDS = 30;

    /**
     * An audio unit may call back long after we stopped waiting, and native code does not
     * keep a java block alive, so we have to.
     */
    private static final Set<BlockLiteral> pendingBlocks = ConcurrentHashMap.newKeySet();

    private AVAudioEngine engine;
    private AVAudioPlayerNode player;
    /** between {@link #player} and {@link #unit} */
    private AVAudioMixerNode converter;
    private volatile AVAudioUnit unit;
    /** AudioUnit, the v2 handle of {@link #unit} */
    private volatile Pointer handle;
    private Entry entry;
    private NSWindow window;
    private float volume = .5f;
    /** {@code null} means the built-in one */
    private File soundFile;

//#region components

    /** every installed audio unit this host can wire up, ordered by kind, manufacturer and name */
    public static List<Entry> list() {
        List<Entry> result = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            AudioComponentDescription description = new AudioComponentDescription();
            description.componentType = kind.type;
            for (AVAudioUnitComponent c : AVAudioUnitComponentManager.shared().components(description)) {
                result.add(new Entry(kind, c.manufacturerName(), c.name(), c.versionString(), c));
            }
        }
        result.sort(Comparator.comparing(Entry::kind)
                .thenComparing(Entry::manufacturer, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Entry::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    /** @throws IllegalArgumentException no such audio unit */
    public static Entry find(List<Entry> entries, String spec) {
        return entries.stream()
                .filter(e -> e.spec().trim().equals(spec.trim()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no such AudioUnit: " + spec));
    }

    private static int fourCC(String value) {
        return ByteUtil.readBeInt(value.getBytes());
    }

    private static String fourCC(int value) {
        return new String(ByteUtil.getBeBytes(value));
    }

//#endregion

//#region life cycle

    /**
     * Replaces the current audio unit.
     *
     * @throws IllegalStateException the audio unit cannot be instantiated. once AWT is up that is always
     *                               the case for audio units macOS hosts out of process, i.e. intel
     *                               only ones on apple silicon
     */
    public void load(Entry entry) {
        unload();

        // check first, connecting an unsupported format raises an NSException, which aborts the jvm
        int[] channels = entry.kind().takesAudio() ? effectChannels(entry) : null;

        AVAudioUnit unit = AVAudioUnit.instantiate(entry.description(), 0);
        if (unit == null) {
            throw new IllegalStateException("cannot instantiate " + entry);
        }

        engine = AVAudioEngine.newInstance();
        engine.attachNode(unit);
        if (entry.kind().takesAudio()) {
            AVAudioFormat input = AVAudioFormat.init(AVAudioFormat.PCMFormatFloat32, SAMPLE_RATE, channels[0], false);
            AVAudioFormat output = AVAudioFormat.init(AVAudioFormat.PCMFormatFloat32, SAMPLE_RATE, channels[1], false);
            player = AVAudioPlayerNode.newInstance();
            converter = AVAudioMixerNode.newInstance();
            engine.attachNode(player);
            engine.attachNode(converter);
            engine.connect_to_format(unit, engine.mainMixerNode(), output);
            engine.connect_to_format(converter, unit, input);
            engine.connect_to_format(player, converter, input);
        } else {
            engine.connect_to_format(unit, engine.mainMixerNode(), null);
        }
        engine.mainMixerNode().setOutputVolume(volume);
        engine.prepare();
        if (!engine.start()) {
            unload();
            throw new IllegalStateException("cannot start AVAudioEngine with " + entry);
        }
        this.entry = entry;
        this.handle = unit.audioUnit();
        this.unit = unit;
logger.log(Level.DEBUG, "loaded: " + entry.spec() + ", " + entry);
    }

    /** @return the number of input and output channels */
    private static int[] effectChannels(Entry entry) {
        for (int[] channels : new int[][] {{2, 2}, {1, 2}, {1, 1}}) {
            if (entry.component().supportsNumberInputChannels_outputChannels(channels[0], channels[1])) {
                return channels;
            }
        }
        throw new UnsupportedOperationException(entry + " takes neither stereo nor mono");
    }

    /** closes the panel and stops the sound, does nothing when nothing is loaded */
    public void unload() {
        unit = null;
        handle = null;
        entry = null;
        if (window != null) {
            NSWindow window = this.window;
            this.window = null;
            Foundation.runOnMainThread(window::close);
        }
        if (player != null) {
            player.stop();
            player = null;
            converter = null;
        }
        if (engine != null) {
            engine.stop();
            engine = null;
        }
    }

    /** the loaded one or {@code null} */
    public Entry getEntry() {
        return entry;
    }

    /** @param volume 0 ~ 1 */
    public void setVolume(float volume) {
        this.volume = volume;
        if (engine != null) {
            engine.mainMixerNode().setOutputVolume(volume);
        }
    }

//#endregion

//#region panel

    /**
     * Opens the audio unit's own panel or brings it to the front.
     *
     * @return false when the audio unit does not have one
     */
    public boolean showPanel() {
        if (window == null) {
            NSViewController controller = requestViewController();
            if (controller == null) {
                return false;
            }
            String title = entry.toString();
            window = Foundation.callOnMainThread(() -> {
                NSWindow window = NSWindow.windowWithContentViewController(controller);
                window.setReleasedWhenClosed(false); // the user may close it and want it back
                window.setTitle(title);
                window.center();
                return window;
            });
        }
        NSWindow window = this.window;
        Foundation.runOnMainThread(() -> window.makeKeyAndOrderFront(null));
        return true;
    }

    /** whether the panel is on the screen, the user is free to close it */
    public boolean isPanelVisible() {
        NSWindow window = this.window;
        return window != null && Foundation.callOnMainThread(window::isVisible);
    }

    private NSViewController requestViewController() {
        CompletableFuture<NSViewController> result = new CompletableFuture<>();
        BlockLiteral[] self = new BlockLiteral[1];
        self[0] = block((AUAudioUnit.AUViewControllerBase) (literal, id) -> {
            // wrapping retains it, so do that before returning
            result.complete(id == null || id.isNull() ? null : Rococoa.wrap(id, NSViewController.class));
        });
        pendingBlocks.add(self[0]);
        unit.AUAudioUnit().requestViewControllerWithCompletionHandler(self[0]);
        try {
            return result.get(PANEL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException(entry + " did not come up with a panel", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

//#endregion

//#region control

    /** every parameter of the loaded audio unit */
    public List<AudioUnitParameterInfo> getParameters() {
        return unit.getParameters();
    }

    /** @return NaN when nothing is loaded or the audio unit refuses to tell */
    public float getValue(AudioUnitParameterInfo parameter) {
        AVAudioUnit unit = this.unit;
        if (unit == null) {
            return Float.NaN;
        }
        try {
            return unit.getParameter(parameter.id());
        } catch (IllegalArgumentException e) {
            return Float.NaN;
        }
    }

    public void setValue(AudioUnitParameterInfo parameter, float value) {
        AVAudioUnit unit = this.unit;
        if (unit != null) {
            unit.setParameter(parameter.id(), Math.clamp(value, parameter.minValue, parameter.maxValue));
        }
    }

    /** sends a channel message to the audio unit, ignored when nothing is loaded */
    public void sendMidi(int status, int data1, int data2) {
        Pointer handle = this.handle;
        if (handle != null) {
            int r = AudioToolbox.instance.MusicDeviceMIDIEvent(handle, status, data1, data2, 0);
            if (r != 0) {
logger.log(Level.DEBUG, "MusicDeviceMIDIEvent: " + r);
            }
        }
    }

//#endregion

//#region test sound

    /** @param file what effects are fed with, {@code null} for the built-in sound */
    public void setSoundFile(File file) {
        this.soundFile = file;
    }

    /** loops the test sound through the effect */
    public void startSound() throws IOException {
        if (player == null) {
            throw new IllegalStateException("not an effect");
        }
        AVAudioPCMBuffer buffer = soundFile == null ? arpeggio() : read(soundFile);
        player.stop();
        // a buffer that differs from the connection in format raises an NSException
        engine.disconnectNodeOutput(player);
        engine.connect_to_format(player, converter, buffer.format());
        player.loopBuffer(buffer);
        player.play();
    }

    public void stopSound() {
        if (player != null) {
            player.stop();
        }
    }

    public boolean isSoundPlaying() {
        return player != null && player.isPlaying();
    }

    private static AVAudioPCMBuffer read(File file) throws IOException {
        AVAudioFile audioFile = AVAudioFile.init(file.toPath().toUri());
        AVAudioFormat format = audioFile.processingFormat();
        int frames = (int) Math.min(audioFile.length(), (long) (format.sampleRate() * MAX_SOUND_SECONDS));
        AVAudioPCMBuffer buffer = AVAudioPCMBuffer.init(format, frames);
        ObjCObjectByReference error = new ObjCObjectByReference();
        if (!audioFile.readIntoBuffer_error(buffer, error)) {
            NSError e = error.getValueAs(NSError.class);
            throw new IOException(e != null ? e.description() : "cannot read " + file);
        }
        return buffer;
    }

    /** two seconds of plucked chord, with a gap at the end to hear the tail of a reverb */
    private static AVAudioPCMBuffer arpeggio() {
        int[] notes = {57, 60, 64, 69, 72, 76};
        AVAudioFormat format = AVAudioFormat.init(AVAudioFormat.PCMFormatFloat32, SAMPLE_RATE, 2, false);
        int frames = (int) (SAMPLE_RATE * 2);
        float[] samples = new float[frames];
        for (int n = 0; n < notes.length; n++) {
            double frequency = 440 * Math.pow(2, (notes[n] - 69) / 12d);
            int start = (int) (n * SAMPLE_RATE / 6);
            for (int i = start; i < frames; i++) {
                double t = (i - start) / SAMPLE_RATE;
                double envelope = Math.min(1, t * 500) * Math.exp(-t * 6);
                for (int harmonic = 1; harmonic <= 4; harmonic++) {
                    samples[i] += (float) (.15 / harmonic * envelope * Math.sin(2 * Math.PI * frequency * harmonic * t));
                }
            }
        }
        AVAudioPCMBuffer buffer = AVAudioPCMBuffer.init(format, frames);
        for (int c = 0; c < format.channelCount(); c++) {
            buffer.floatChannelData().getPointer((long) c * Native.POINTER_SIZE).write(0, samples, 0, frames);
        }
        buffer.setFrameLength(frames);
        return buffer;
    }

//#endregion
}
