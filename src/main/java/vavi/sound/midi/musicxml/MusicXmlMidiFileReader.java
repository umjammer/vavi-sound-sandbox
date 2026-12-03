/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.sound.midi.musicxml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;
import javax.sound.midi.InvalidMidiDataException;
import javax.sound.midi.MidiFileFormat;
import javax.sound.midi.Sequence;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import javax.xml.stream.util.StreamReaderDelegate;

import jakarta.xml.bind.JAXBException;
import org.audiveris.proxymusic.ScorePartwise;
import org.audiveris.proxymusic.ScoreTimewise;
import org.audiveris.proxymusic.util.Marshalling;
import vavi.sound.midi.BasicMidiFileReader;

import static java.lang.System.getLogger;


/**
 * MusicXML MidiFileReader implemented by <a href="https://github.com/Audiveris/proxymusic">proxymusic</a>.
 * <p>
 * accepts uncompressed MusicXML (partwise and timewise) and compressed MusicXML (.mxl).
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-02 nsano initial version <br>
 * @see MusicXmlSequence
 */
public class MusicXmlMidiFileReader extends BasicMidiFileReader {

    private static final Logger logger = getLogger(MusicXmlMidiFileReader.class.getName());

    /** bytes to be sniffed for a root element */
    private static final int HEADER_SIZE = 4096;

    /** score-partwise or score-timewise as a root element (not in the DOCTYPE, comments are removed before) */
    private static final Pattern ROOT = Pattern.compile("<(score-partwise|score-timewise)[\\s>/]");

    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);

    /** .mxl container rootfile */
    private static final Pattern ROOTFILE = Pattern.compile("<rootfile\\s[^>]*full-path\\s*=\\s*[\"']([^\"']+)[\"']");

    private enum Type { XML, MXL }

    @Override
    public Sequence getSequence(InputStream is) throws InvalidMidiDataException, IOException {

        if (!is.markSupported()) {
            throw new IOException("mark not supported: " + is);
        }

        // whole the stream is marked, because zip or xml must be read entirely before the validation finishes
        is.mark(Integer.MAX_VALUE);
        boolean success = false;
        try {
            Type type = sniff(is.readNBytes(HEADER_SIZE));
            if (type == null) {
                throw new InvalidMidiDataException("not a MusicXML");
            }
            is.reset();
logger.log(Level.DEBUG, "type: " + type);

            byte[] xml;
            if (type == Type.MXL) {
                try {
                    xml = extract(is);
                } catch (ZipException e) {
                    throw (InvalidMidiDataException) new InvalidMidiDataException(e.getMessage()).initCause(e);
                }
            } else {
                xml = is.readAllBytes();
            }
            if (xml == null) {
                throw new InvalidMidiDataException("not a MusicXML (zip)");
            }

            Object score = unmarshal(xml);

            Sequence sequence;
            if (score instanceof ScorePartwise partwise) {
                sequence = new MusicXmlSequence(partwise).toMidiSequence();
            } else if (score instanceof ScoreTimewise timewise) {
                sequence = new MusicXmlSequence(MusicXmlSequence.toPartwise(timewise)).toMidiSequence();
            } else {
                throw new InvalidMidiDataException("unsupported root: " + (score == null ? null : score.getClass().getName()));
            }
            success = true;
            return sequence;
        } finally {
            if (!success) {
                // let other readers try
                try {
                    is.reset();
                } catch (IOException e) {
logger.log(Level.DEBUG, e);
                }
            }
        }
    }

    /**
     * {@link BasicMidiFileReader#getMidiFileFormat(InputStream)} writes a sequence as type 0,
     * that fails for a multi track sequence.
     */
    @Override
    public MidiFileFormat getMidiFileFormat(InputStream stream) throws InvalidMidiDataException, IOException {
        Sequence sequence = getSequence(stream);
        return new MidiFileFormat(1, sequence.getDivisionType(), sequence.getResolution(),
                MidiFileFormat.UNKNOWN_LENGTH, sequence.getMicrosecondLength());
    }

    /**
     * proxymusic's {@link Marshalling#unmarshal(InputStream)} supports only score-partwise (and opus),
     * so score-timewise is unmarshalled by its jaxb context directly in the same manner.
     */
    private static Object unmarshal(byte[] xml) throws InvalidMidiDataException {
        try {
            Object score = Marshalling.unmarshal(new ByteArrayInputStream(xml));
            if (score != null) {
                return score;
            }

            XMLInputFactory factory = XMLInputFactory.newInstance();
            factory.setProperty(XMLInputFactory.SUPPORT_DTD, false); // don't fetch dtd
            factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
            XMLStreamReader reader = new StreamReaderDelegate(factory.createXMLStreamReader(new ByteArrayInputStream(xml))) {
                @Override public QName getAttributeName(int index) {
                    // MusicXML uses xlink attributes w/o declaring the namespace
                    if ("xlink".equals(getAttributePrefix(index))) {
                        return new QName(XLINK, super.getAttributeName(index).getLocalPart(), "xlink");
                    }
                    return super.getAttributeName(index);
                }
            };
            while (reader.hasNext() && !reader.isStartElement()) {
                reader.next();
            }
            if (!reader.isStartElement() || !"score-timewise".equals(reader.getLocalName())) {
                throw new InvalidMidiDataException("unsupported root: " + (reader.isStartElement() ? reader.getLocalName() : null));
            }
            return Marshalling.getContext(ScoreTimewise.class).createUnmarshaller().unmarshal(reader, ScoreTimewise.class).getValue();
        } catch (Marshalling.UnmarshallingException | JAXBException | XMLStreamException e) {
logger.log(Level.DEBUG, e);
            throw (InvalidMidiDataException) new InvalidMidiDataException(e.getMessage()).initCause(e);
        }
    }

    private static final String XLINK = "http://www.w3.org/1999/xlink";

    /** @return null when not a MusicXML */
    static Type sniff(byte[] header) {
        if (header.length >= 4 && header[0] == 'P' && header[1] == 'K' && header[2] == 3 && header[3] == 4) {
            // zip, an mxl candidate. the entries order is not always mimetype, container, ... so validate it on extracting
            return Type.MXL;
        }
        String s = COMMENT.matcher(decode(header.length > HEADER_SIZE ? Arrays.copyOf(header, HEADER_SIZE) : header)).replaceAll("");
        return ROOT.matcher(s).find() ? Type.XML : null;
    }

    /** detects utf-16 by BOM or zero bytes, otherwise ascii compatible */
    private static String decode(byte[] header) {
        Charset cs = StandardCharsets.UTF_8;
        if (header.length >= 2) {
            int b0 = header[0] & 0xff, b1 = header[1] & 0xff;
            if ((b0 == 0xfe && b1 == 0xff) || (b0 == 0 && b1 == '<')) {
                cs = StandardCharsets.UTF_16BE;
            } else if ((b0 == 0xff && b1 == 0xfe) || (b0 == '<' && b1 == 0)) {
                cs = StandardCharsets.UTF_16LE;
            }
        }
        return new String(header, cs);
    }

    /**
     * extracts a root MusicXML file from a compressed MusicXML (.mxl).
     * @return null when not found
     */
    static byte[] extract(InputStream is) throws IOException {
        Map<String, byte[]> entries = new HashMap<>();
        ZipInputStream zis = new ZipInputStream(is);
        ZipEntry entry;
        while ((entry = zis.getNextEntry()) != null) {
            if (!entry.isDirectory()) {
                entries.put(entry.getName(), zis.readAllBytes());
            }
        }

        byte[] container = entries.get("META-INF/container.xml");
        if (container != null) {
            Matcher m = ROOTFILE.matcher(decode(container));
            if (m.find()) {
logger.log(Level.DEBUG, "rootfile: " + m.group(1));
                byte[] root = entries.get(m.group(1));
                if (root != null && sniff(root) == Type.XML) {
                    return root;
                }
            }
        }
        // fallback: the first xml not in META-INF
        return entries.entrySet().stream()
                .filter(e -> !e.getKey().startsWith("META-INF/"))
                .filter(e -> e.getKey().endsWith(".xml") || e.getKey().endsWith(".musicxml"))
                .map(Map.Entry::getValue)
                .filter(b -> sniff(b) == Type.XML)
                .findFirst().orElse(null);
    }
}
