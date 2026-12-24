/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package audiounit;

import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JTable;
import javax.swing.Timer;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableRowSorter;

import vavix.rococoa.avfoundation.AudioUnitParameterInfo;
import vavix.rococoa.avfoundation.AudioUnitParameterInfo.Unit;


/**
 * Every parameter of an audio unit, for those without a panel of their own, or to see what the panel
 * is doing. Drag a bar to change a value, double-click it to get the default back.
 * <p>
 * The values on the screen are polled, so they follow the audio unit's panel.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-24 nsano initial version <br>
 */
class ParameterTable extends JTable {

    private static final int NAME = 0;
    private static final int BAR = 1;
    private static final int VALUE = 2;

    private static final int POLLING_MILLIS = 200;

    private final AudioUnitHost host;
    private final Model model = new Model();
    private List<AudioUnitParameterInfo> parameters = List.of();
    private float[] values = {};

    /** @param host asked for and told the values */
    ParameterTable(AudioUnitHost host) {
        this.host = host;
        setModel(model);
        setRowSorter(new TableRowSorter<>(model));
        getTableHeader().setReorderingAllowed(false);
        getColumnModel().getColumn(BAR).setCellRenderer(new Bar());
        getColumnModel().getColumn(NAME).setPreferredWidth(200);
        getColumnModel().getColumn(BAR).setPreferredWidth(260);
        getColumnModel().getColumn(VALUE).setPreferredWidth(120);

        MouseAdapter mouse = new MouseAdapter() {
            private int dragged = -1;

            @Override
            public void mousePressed(MouseEvent e) {
                int row = rowAtPoint(e.getPoint());
                dragged = row >= 0 && columnAtPoint(e.getPoint()) == BAR ? convertRowIndexToModel(row) : -1;
                if (dragged >= 0 && e.getClickCount() == 2) {
                    set(dragged, parameters.get(dragged).defaultValue);
                    dragged = -1;
                } else {
                    mouseDragged(e);
                }
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (dragged >= 0 && dragged < parameters.size()) {
                    Rectangle cell = getCellRect(convertRowIndexToView(dragged), BAR, false);
                    double position = Math.clamp((e.getX() - cell.x) / (double) cell.width, 0, 1);
                    set(dragged, toValue(parameters.get(dragged), position));
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                dragged = -1;
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);

        new Timer(POLLING_MILLIS, e -> poll()).start();
    }

    void setParameters(List<AudioUnitParameterInfo> parameters) {
        this.parameters = parameters;
        this.values = new float[parameters.size()];
        Arrays.fill(values, Float.NaN);
        model.fireTableDataChanged();
        poll();
    }

    /** reads the rows on the screen only, there are audio units with thousands of parameters */
    private void poll() {
        Rectangle visible = getVisibleRect();
        if (visible.isEmpty()) {
            return;
        }
        int first = rowAtPoint(visible.getLocation());
        int last = rowAtPoint(new java.awt.Point(visible.x, visible.y + visible.height - 1));
        if (first < 0) {
            return;
        }
        for (int row = first; row <= (last < 0 ? getRowCount() - 1 : last); row++) {
            refresh(convertRowIndexToModel(row));
        }
    }

    private void refresh(int index) {
        float value = host.getValue(parameters.get(index));
        if (Float.compare(value, values[index]) != 0) {
            values[index] = value;
            int row = convertRowIndexToView(index);
            repaint(getCellRect(row, BAR, true).union(getCellRect(row, VALUE, true)));
        }
    }

    private void set(int index, float value) {
        AudioUnitParameterInfo parameter = parameters.get(index);
        if (parameter.isWritable()) {
            host.setValue(parameter, value);
            refresh(index);
        }
    }

//#region value <-> position

    private static boolean isLogarithmic(AudioUnitParameterInfo p) {
        return p.minValue > 0 && (p.isLogarithmic() || p.unit() == Unit.hertz);
    }

    private static boolean isDiscrete(AudioUnitParameterInfo p) {
        return p.unit() == Unit.indexed || p.unit() == Unit.bool;
    }

    static float toValue(AudioUnitParameterInfo p, double position) {
        double value = isLogarithmic(p) ?
                p.minValue * Math.pow(p.maxValue / (double) p.minValue, position) :
                p.minValue + ((double) p.maxValue - p.minValue) * position;
        return (float) (isDiscrete(p) ? Math.rint(value) : value);
    }

    static double toPosition(AudioUnitParameterInfo p, float value) {
        if (Float.isNaN(value) || p.maxValue <= p.minValue) {
            return 0;
        }
        double position = isLogarithmic(p) ?
                Math.log(value / (double) p.minValue) / Math.log(p.maxValue / (double) p.minValue) :
                (value - (double) p.minValue) / ((double) p.maxValue - p.minValue);
        return Math.clamp(position, 0, 1);
    }

//#endregion

    private static String unitName(Unit unit) {
        return switch (unit) {
            case percent -> " %";
            case seconds -> " s";
            case milliseconds -> " ms";
            case hertz -> " Hz";
            case cents, absoluteCents -> " cent";
            case relativeSemiTones -> " semitone";
            case decibels -> " dB";
            case degrees -> " °";
            case meters -> " m";
            case octaves -> " oct";
            case BPM -> " bpm";
            default -> "";
        };
    }

    private class Model extends AbstractTableModel {

        @Override
        public int getRowCount() {
            return parameters == null ? 0 : parameters.size(); // null: called by the super constructor
        }

        @Override
        public int getColumnCount() {
            return 3;
        }

        @Override
        public String getColumnName(int column) {
            return List.of("Parameter", "", "Value").get(column);
        }

        @Override
        public Object getValueAt(int row, int column) {
            AudioUnitParameterInfo parameter = parameters.get(row);
            float value = values[row];
            return switch (column) {
                case NAME -> parameter.name();
                case BAR -> row;
                default -> Float.isNaN(value) ? "-" :
                        parameter.unit() == Unit.bool ? (value != 0 ? "on" : "off") :
                        parameter.unit() == Unit.indexed ? String.valueOf(Math.round(value)) :
                        "%.3f%s".formatted(value, unitName(parameter.unit()));
            };
        }
    }

    private class Bar extends JComponent implements TableCellRenderer {

        private int index;

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean selected, boolean focused, int row, int column) {
            index = (Integer) value;
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            AudioUnitParameterInfo parameter = parameters.get(index);
            int height = getHeight() - 5;
            g.setColor(Color.lightGray);
            g.fillRect(0, 2, getWidth() - 1, height);
            g.setColor(parameter.isWritable() ? new Color(0x3d7eb8) : Color.gray);
            g.fillRect(0, 2, (int) ((getWidth() - 1) * toPosition(parameter, values[index])), height);
        }
    }
}
