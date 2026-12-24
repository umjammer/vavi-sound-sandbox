/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package audiounit;

import java.awt.BorderLayout;
import java.awt.EventQueue;
import java.awt.FlowLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.RowFilter;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableModel;
import javax.swing.table.TableRowSorter;

import audiounit.AudioUnitHost.Entry;
import audiounit.AudioUnitHost.Kind;
import vavix.rococoa.avfoundation.AudioUnitParameterInfo;

import static java.lang.System.getLogger;


/**
 * Controls the AudioUnits installed in this mac: double-click one in the list to load it, then
 * <li> its own panel opens, when it has one </li>
 * <li> its parameters are listed, and stay in sync with the panel </li>
 * <li> play instruments by the keyboard at the bottom </li>
 * <li> feed effects with a built-in sound or an audio file </li>
 * <p>
 * usage: {@code java audiounit.AudioUnitHostApplication [type:manufacturer:subtype]}
 * ex. {@code aumu:Ftcr:mc5p}, the one to begin with
 * <p>
 * Audio units macOS has to host out of process (intel only ones on apple silicon) can be
 * instantiated only before AWT is up. When one of those is chosen, it is opened by another
 * process of this application, which gets it as the argument and loads it first thing.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-24 nsano initial version <br>
 */
public class AudioUnitHostApplication extends JFrame {

    private static final Logger logger = getLogger(AudioUnitHostApplication.class.getName());

    private final AudioUnitHost host;
    private final List<Entry> entries;

    /** the only thread that uses {@link #host}, loading and opening a panel take their time */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "AudioUnitHost");
        thread.setDaemon(true);
        return thread;
    });

    private final JTable table;
    private final ParameterTable parameterTable;
    private final KeyboardPanel keyboard;
    private final JLabel title = new JLabel("double-click an AudioUnit to load it");
    private final JLabel status = new JLabel(" ");
    private final JButton loadButton = new JButton("Load");
    private final JButton panelButton = new JButton("Show Panel");
    private final JButton playButton = new JButton("Play");
    private final JButton stopButton = new JButton("Stop");
    private final JComboBox<String> soundBox = new JComboBox<>(new String[] {"Built-in sound", "Audio file..."});
    private File soundFile;

    public static void main(String[] args) throws Exception {
        List<Entry> entries = AudioUnitHost.list();
        AudioUnitHost host = new AudioUnitHost();
        String error = null;
        if (args.length > 0) {
            // before AWT is up, see the class comment
            try {
                host.load(AudioUnitHost.find(entries, args[0]));
            } catch (RuntimeException e) {
logger.log(Level.ERROR, e.getMessage(), e);
                error = "cannot load " + args[0] + ": " + e.getMessage();
            }
        }
        String message = error;
        EventQueue.invokeLater(() -> {
            AudioUnitHostApplication application = new AudioUnitHostApplication(host, entries);
            application.setVisible(true);
            if (message != null) {
                application.status.setText(message);
            } else if (host.getEntry() != null) {
                application.run("opening " + host.getEntry(), application::present);
            }
        });
    }

    AudioUnitHostApplication(AudioUnitHost host, List<Entry> entries) {
        super("AudioUnit Host");
        this.host = host;
        this.entries = entries;
        this.table = createTable();
        this.parameterTable = new ParameterTable(host);
        this.keyboard = new KeyboardPanel((note, velocity) -> host.sendMidi(velocity > 0 ? 0x90 : 0x80, note, velocity));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, createListPanel(), createControlPanel());
        split.setDividerLocation(460);
        status.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));

        JPanel south = new JPanel(new BorderLayout());
        south.add(keyboard, BorderLayout.CENTER);
        south.add(status, BorderLayout.SOUTH);

        add(split, BorderLayout.CENTER);
        add(south, BorderLayout.SOUTH);
        setSize(1100, 720);
        setLocationByPlatform(true);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                quit();
            }
        });
        updateControls(null);
    }

//#region gui

    private JTable createTable() {
        String[] columns = {"Type", "Manufacturer", "Name", "Version"};
        TableModel model = new AbstractTableModel() {
            @Override
            public int getRowCount() {
                return entries.size();
            }

            @Override
            public int getColumnCount() {
                return columns.length;
            }

            @Override
            public String getColumnName(int column) {
                return columns[column];
            }

            @Override
            public Object getValueAt(int row, int column) {
                Entry entry = entries.get(row);
                return switch (column) {
                    case 0 -> entry.kind();
                    case 1 -> entry.manufacturer();
                    case 2 -> entry.name();
                    default -> entry.version();
                };
            }
        };
        JTable table = new JTable(model);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setRowSorter(new TableRowSorter<>(model));
        table.getColumnModel().getColumn(2).setPreferredWidth(160);
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) {
                    loadSelected();
                }
            }
        });
        table.getSelectionModel().addListSelectionListener(e -> loadButton.setEnabled(table.getSelectedRow() >= 0));
        return table;
    }

    private JPanel createListPanel() {
        JComboBox<Object> kindBox = new JComboBox<>();
        kindBox.addItem("All");
        for (Kind kind : Kind.values()) {
            kindBox.addItem(kind);
        }
        JTextField searchField = new JTextField();
        Runnable filter = () -> {
            Object kind = kindBox.getSelectedItem();
            String text = searchField.getText().trim().toLowerCase();
            @SuppressWarnings("unchecked")
            TableRowSorter<TableModel> sorter = (TableRowSorter<TableModel>) table.getRowSorter();
            sorter.setRowFilter(new RowFilter<>() {
                @Override
                public boolean include(Entry<? extends TableModel, ? extends Integer> row) {
                    AudioUnitHost.Entry entry = entries.get(row.getIdentifier());
                    return (!(kind instanceof Kind) || entry.kind() == kind) && entry.toString().toLowerCase().contains(text);
                }
            });
        };
        kindBox.addActionListener(e -> filter.run());
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                filter.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                filter.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                filter.run();
            }
        });
        loadButton.setEnabled(false);
        loadButton.addActionListener(e -> loadSelected());

        JPanel north = new JPanel(new BorderLayout());
        north.add(kindBox, BorderLayout.WEST);
        north.add(searchField, BorderLayout.CENTER);
        north.add(loadButton, BorderLayout.EAST);
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(north, BorderLayout.NORTH);
        panel.add(new JScrollPane(table), BorderLayout.CENTER);
        return panel;
    }

    private JPanel createControlPanel() {
        panelButton.addActionListener(e -> run("opening the panel", this::openPanel));
        playButton.addActionListener(e -> run("playing", () -> {
            host.setSoundFile(soundFile);
            host.startSound();
            return "playing " + (soundFile == null ? "the built-in sound" : soundFile.getName());
        }));
        stopButton.addActionListener(e -> run("stopping", () -> {
            host.stopSound();
            return " ";
        }));
        soundBox.addActionListener(e -> chooseSound());
        JSlider volume = new JSlider(0, 100, 50);
        volume.addChangeListener(e -> {
            float value = volume.getValue() / 100f;
            worker.execute(() -> host.setVolume(value));
        });

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttons.add(panelButton);
        buttons.add(soundBox);
        buttons.add(playButton);
        buttons.add(stopButton);
        JPanel volumePanel = new JPanel(new BorderLayout());
        volumePanel.add(new JLabel(" Volume"), BorderLayout.WEST);
        volumePanel.add(volume, BorderLayout.CENTER);
        title.setBorder(BorderFactory.createEmptyBorder(6, 6, 0, 6));

        JPanel north = new JPanel(new BorderLayout());
        north.add(title, BorderLayout.NORTH);
        north.add(buttons, BorderLayout.CENTER);
        north.add(volumePanel, BorderLayout.SOUTH);
        JPanel panel = new JPanel(new BorderLayout());
        panel.add(north, BorderLayout.NORTH);
        panel.add(new JScrollPane(parameterTable), BorderLayout.CENTER);
        return panel;
    }

    private void chooseSound() {
        soundFile = null;
        if (soundBox.getSelectedIndex() == 1) {
            JFileChooser chooser = new JFileChooser();
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                soundFile = chooser.getSelectedFile();
                status.setText(soundFile.getPath());
            } else {
                soundBox.setSelectedIndex(0);
            }
        }
    }

    /** @param entry the loaded one or {@code null} */
    private void updateControls(Entry entry) {
        boolean audio = entry != null && entry.kind().takesAudio();
        panelButton.setEnabled(entry != null);
        soundBox.setEnabled(audio);
        playButton.setEnabled(audio);
        stopButton.setEnabled(audio);
        keyboard.setEnabled(entry != null && entry.kind().takesMidi());
        keyboard.repaint();
        if (entry != null) {
            title.setText("%s (%s)".formatted(entry, entry.spec()));
            setTitle("AudioUnit Host - " + entry);
        } else {
            title.setText("double-click an AudioUnit to load it");
            setTitle("AudioUnit Host");
        }
    }

//#endregion

//#region actions

    private interface Action {
        /** @return what to say in the status line when done */
        String run() throws IOException;
    }

    /** does something with the host off the event dispatch thread */
    private void run(String what, Action action) {
        status.setText(what + "...");
        worker.execute(() -> {
            String message;
            try {
                message = action.run();
            } catch (IOException | RuntimeException e) {
logger.log(Level.ERROR, e.getMessage(), e);
                message = what + " failed: " + e.getMessage();
            }
            String result = message;
            EventQueue.invokeLater(() -> status.setText(result));
        });
    }

    private void loadSelected() {
        int row = table.getSelectedRow();
        if (row < 0) {
            return;
        }
        Entry entry = entries.get(table.convertRowIndexToModel(row));
        keyboard.releaseAll();
        parameterTable.setParameters(List.of());
        updateControls(null);
        run("loading " + entry, () -> {
            try {
                host.load(entry);
            } catch (IllegalStateException e) {
logger.log(Level.INFO, entry + ": " + e.getMessage());
                launch(entry);
                return entry + " cannot be loaded into this process, opening it in another one";
            }
            return present();
        });
    }

    /** shows what has just been loaded */
    private String present() {
        Entry entry = host.getEntry();
        List<AudioUnitParameterInfo> parameters = host.getParameters();
        EventQueue.invokeLater(() -> {
            updateControls(entry);
            parameterTable.setParameters(parameters);
        });
        return openPanel();
    }

    private String openPanel() {
        return host.showPanel() ? " " : host.getEntry() + " has no panel of its own, use the parameters";
    }

    /** opens an audio unit by another process of this application */
    private static void launch(Entry entry) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> !a.startsWith("-agentlib:jdwp")) // the debugger's port is taken
                .forEach(command::add);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(AudioUnitHostApplication.class.getName());
        command.add(entry.spec());
        new ProcessBuilder(command).inheritIO().start();
    }

    private void quit() {
        keyboard.releaseAll();
        setVisible(false);
        worker.execute(host::unload);
        worker.shutdown();
        new Thread(() -> {
            try {
                // an audio unit that hangs must not keep us from quitting
                worker.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignore) {
            }
            System.exit(0);
        }).start();
    }

//#endregion
}
