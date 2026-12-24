/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package audiounit;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.swing.JComponent;


/**
 * A piano keyboard played by the mouse, or by the computer keyboard while it has the focus
 * ({@code Z S X D C ...} for the lower, {@code Q 2 W 3 E ...} for the upper octave).
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-24 nsano initial version <br>
 */
class KeyboardPanel extends JComponent {

    interface Listener {
        /** @param velocity 0 means note off */
        void note(int note, int velocity);
    }

    private static final int FIRST = 36;
    private static final int LAST = 96;
    private static final int VELOCITY = 96;

    /** key codes from C on */
    private static final String LOWER = "ZSXDCVGBHNJM";
    private static final String UPPER = "Q2W3ER5T6Y7UI9O0P";

    private final Listener listener;
    private final Set<Integer> sounding = new TreeSet<>();
    /** what each held computer key plays */
    private final Map<Integer, Integer> held = new HashMap<>();
    private int mouseNote = -1;

    KeyboardPanel(Listener listener) {
        this.listener = listener;
        setPreferredSize(new Dimension(720, 90));
        setFocusable(true);

        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                requestFocusInWindow();
                play(noteAt(e.getX(), e.getY()));
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                play(noteAt(e.getX(), e.getY()));
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                play(-1);
            }

            private void play(int note) {
                if (note != mouseNote) {
                    off(mouseNote);
                    mouseNote = note;
                    on(note);
                }
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);

        addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                int note = noteFor(e.getKeyCode());
                if (note >= 0 && !e.isMetaDown() && held.putIfAbsent(e.getKeyCode(), note) == null) {
                    on(note);
                }
            }

            @Override
            public void keyReleased(KeyEvent e) {
                Integer note = held.remove(e.getKeyCode());
                if (note != null) {
                    off(note);
                }
            }
        });
        // key releases go elsewhere from now on
        addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                releaseAll();
            }
        });
    }

    void releaseAll() {
        for (int note : Set.copyOf(sounding)) {
            off(note);
        }
        held.clear();
        mouseNote = -1;
    }

    private void on(int note) {
        if (note >= 0 && isEnabled() && sounding.add(note)) {
            listener.note(note, VELOCITY);
            repaint();
        }
    }

    private void off(int note) {
        if (sounding.remove(note)) {
            listener.note(note, 0);
            repaint();
        }
    }

    private static int noteFor(int keyCode) {
        int i = LOWER.indexOf(keyCode);
        if (i >= 0) {
            return 48 + i;
        }
        i = UPPER.indexOf(keyCode);
        return i >= 0 ? 60 + i : -1;
    }

    private static boolean isBlack(int note) {
        return switch (note % 12) {
            case 1, 3, 6, 8, 10 -> true;
            default -> false;
        };
    }

    private static int whitesBelow(int note) {
        int count = 0;
        for (int n = FIRST; n < note; n++) {
            if (!isBlack(n)) {
                count++;
            }
        }
        return count;
    }

    private double whiteWidth() {
        return getWidth() / (double) whitesBelow(LAST + 1);
    }

    private int left(int note) {
        double x = whitesBelow(note) * whiteWidth();
        return (int) (isBlack(note) ? x - whiteWidth() * .3 : x);
    }

    private int right(int note) {
        return isBlack(note) ? left(note) + (int) (whiteWidth() * .6) : (int) ((whitesBelow(note) + 1) * whiteWidth());
    }

    private int blackHeight() {
        return getHeight() * 6 / 10;
    }

    private int noteAt(int x, int y) {
        for (boolean black : new boolean[] {true, false}) {
            for (int n = FIRST; n <= LAST; n++) {
                if (isBlack(n) == black && x >= left(n) && x < right(n) && y >= 0 && y < (black ? blackHeight() : getHeight())) {
                    return n;
                }
            }
        }
        return -1;
    }

    @Override
    protected void paintComponent(Graphics g) {
        for (boolean black : new boolean[] {false, true}) {
            for (int n = FIRST; n <= LAST; n++) {
                if (isBlack(n) != black) {
                    continue;
                }
                int width = right(n) - left(n);
                int height = black ? blackHeight() : getHeight() - 1;
                Color color = black ? Color.darkGray : Color.white;
                g.setColor(!isEnabled() ? Color.lightGray : sounding.contains(n) ? Color.orange : color);
                g.fillRect(left(n), 0, width, height);
                g.setColor(Color.gray);
                g.drawRect(left(n), 0, width, height);
            }
        }
    }
}
