package opensuite.ui;

import opensuite.core.HttpMessage;
import opensuite.core.HttpService;
import opensuite.core.Settings;
import opensuite.proxy.BrowserFlags;
import opensuite.proxy.RenderBrowser;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.Scrollable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.awt.image.BufferedImage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The message editor's Render view: a response as a browser shows it.
 *
 * <p>The page is drawn by {@link RenderBrowser} and shown here as a picture.
 * Only a view that is on screen has one: a view that is hidden, by another
 * tab of the editor or of the window, lets its picture go and asks for it
 * again when it is next looked at.
 *
 * <p>Without a browser to draw with, the response is shown by the text pane
 * the editor hands over, which reads the markup alone and fetches nothing.
 */
final class RenderView extends JPanel {
    /** A response body past this is not handed to the browser. */
    private static final int MAX_BODY = 20 * 1024 * 1024;
    private static final String WAIT = "wait", PICTURE = "picture", PLAIN = "plain";

    /** One page is drawn at a time, for all the editors. */
    private static final ExecutorService DRAWING = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "opensuite-render-view");
        t.setDaemon(true);
        return t;
    });

    private final CardLayout cards = new CardLayout();
    private final JPanel body = new JPanel(cards);
    private final JLabel waiting = Ui.label("");
    /** A line above the page saying how it is shown, when that is not as a browser shows it. Plain text, wrapped to the view. */
    private final JTextArea note = new JTextArea();
    private final Picture picture = new Picture();
    private final JScrollPane pictureScroll = Ui.scroll(picture);
    /** Fills the editor's text pane with the response, for when there is no browser. */
    private final Runnable plainFill;
    private final Timer resized;

    private Settings settings;
    private HttpService service;
    private HttpMessage request, response;
    /** What the view shows or is having drawn: the response, the size and the settings it was asked under. */
    private String shown;
    private RenderBrowser.Page drawing;

    RenderView(JComponent plainPane, Runnable plainFill) {
        super(new BorderLayout());
        this.plainFill = plainFill;
        waiting.setHorizontalAlignment(SwingConstants.CENTER);
        waiting.setForeground(Theme.MUTED);
        JPanel wait = new JPanel(new BorderLayout());
        wait.setBackground(Theme.CONTENT);
        wait.add(waiting, BorderLayout.CENTER);
        note.setEditable(false);
        note.setFocusable(false);
        note.setLineWrap(true);
        note.setWrapStyleWord(true);
        note.setFont(Ui.PLAIN);
        note.setForeground(Theme.MUTED);
        note.setBackground(Theme.BG);
        note.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        note.setVisible(false);
        pictureScroll.setBorder(null);
        pictureScroll.getViewport().setBackground(Color.WHITE);
        JScrollPane plain = Ui.scroll(plainPane);
        plain.setBorder(null);
        body.add(wait, WAIT);
        body.add(pictureScroll, PICTURE);
        body.add(plain, PLAIN);
        add(note, BorderLayout.NORTH);
        add(body, BorderLayout.CENTER);
        setBorder(BorderFactory.createLineBorder(Ui.GRID));

        // A page is laid out for the width it is given, so a view made wider or narrower is drawn again.
        resized = new Timer(300, e -> refresh());
        resized.setRepeats(false);
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { if (shown != null) resized.restart(); }
        });
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) == 0) return;
            if (isShowing()) refresh(); else release();
        });
    }

    /** The response to show, with the request that brought it and where it came from. */
    void show(Settings settings, HttpService service, HttpMessage request, HttpMessage response) {
        this.settings = settings;
        this.service = service;
        this.request = request;
        this.response = response;
        refresh();
    }

    /** Another view of the editor is being looked at: nothing of the response is kept here. */
    void clear() {
        response = null;
        request = null;
        service = null;
        release();
    }

    /** Let go of the picture, and of a page still being drawn. Nothing is held until the view is looked at again. */
    private void release() {
        resized.stop();
        if (drawing != null) { drawing.cancel(); drawing = null; }
        shown = null;
        picture.set(null, 1);
    }

    private void refresh() {
        if (response == null || !isShowing()) return;
        // Room is kept for the scroll bar a long page brings, so that it does not push the page sideways.
        int width = body.getWidth() - pictureScroll.getVerticalScrollBar().getPreferredSize().width, height = body.getHeight();
        if (width <= 0 || height <= 0) { SwingUtilities.invokeLater(() -> { if (shown == null && body.getWidth() > 0) refresh(); }); return; }
        if (response.body().length == 0 || response.body().length > MAX_BODY) { plain(null); return; }
        boolean fetch = settings != null && settings.getBool("render.allowHttp", false);
        boolean noSandbox = settings != null && settings.getBool(BrowserFlags.NO_SANDBOX, false);
        double scale = scale();
        String key = System.identityHashCode(response) + "|" + response.length() + "|" + System.identityHashCode(request) + "|" + service
                + "|" + width + "x" + height + "@" + scale + "|" + fetch + "|" + noSandbox;
        if (key.equals(shown)) return;
        if (drawing != null) drawing.cancel();
        shown = key;
        String url = RenderBrowser.addressOf(service, request);
        // A response with nowhere it came from still has to stand somewhere for the browser to show it.
        RenderBrowser.Page page = new RenderBrowser.Page(url == null ? "http://response.invalid/" : url, response, width, height, scale, fetch);
        drawing = page;
        if (picture.image == null) { waiting.setText("Rendering…"); note.setVisible(false); cards.show(body, WAIT); }
        Settings st = settings;
        DRAWING.execute(() -> {
            RenderBrowser.Shot shot = null;
            RenderBrowser.Unavailable why = null;
            try { shot = RenderBrowser.render(page, st); }
            catch (RenderBrowser.Unavailable e) { why = e; }
            catch (RuntimeException e) { why = null; }
            RenderBrowser.Shot got = shot;
            RenderBrowser.Unavailable failed = why;
            SwingUtilities.invokeLater(() -> {
                if (drawing != page) return;   // the view has moved on, or is hidden
                drawing = null;
                if (got != null) picture(got);
                else plain(failed);
            });
        });
    }

    private void picture(RenderBrowser.Shot shot) {
        picture.set(shot.image, shot.scale);
        pictureScroll.getViewport().setViewPosition(new java.awt.Point(0, 0));
        String says = null;
        if (!shot.scripts) says = "Scripts were not run: the browser is running without its sandbox.";
        if (shot.cut) says = (says == null ? "" : says + " ") + "The page is longer than is drawn here.";
        note(says);
        cards.show(body, PICTURE);
    }

    /** Show the response with the text pane: no browser drew it. */
    private void plain(RenderBrowser.Unavailable why) {
        picture.set(null, 1);
        plainFill.run();
        String says = null;
        if (why != null) {
            says = "Shown without styles, images or scripts: " + (why.page ? "the browser could not draw this response."
                    : why.sandbox ? "the system does not permit the browser's sandbox. See Settings > Tools > Browser."
                    : !RenderBrowser.available() ? "no browser is installed. Settings > Tools > Browser installs one."
                    : "the browser could not be started.");
        }
        note(says);
        cards.show(body, PLAIN);
    }

    private void note(String says) {
        note.setText(says == null ? "" : says);
        note.setVisible(says != null);
    }

    /** Screen dots to a unit of the window's own measure: 1 on an ordinary display, 2 on a dense one. */
    private double scale() {
        GraphicsConfiguration gc = getGraphicsConfiguration();
        double s = gc == null ? 1 : gc.getDefaultTransform().getScaleX();
        return s < 1 ? 1 : s;
    }

    /** The picture of a page, at the size the page was laid out for. */
    private static final class Picture extends JComponent implements Scrollable {
        private BufferedImage image;
        private double scale = 1;

        void set(BufferedImage image, double scale) {
            if (this.image != null && this.image != image) this.image.flush();
            this.image = image;
            this.scale = scale;
            revalidate();
            repaint();
        }

        @Override public Dimension getPreferredSize() {
            return image == null ? new Dimension(0, 0)
                    : new Dimension((int) Math.round(image.getWidth() / scale), (int) Math.round(image.getHeight() / scale));
        }

        @Override protected void paintComponent(Graphics g) {
            if (image == null) return;
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                Dimension d = getPreferredSize();
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.drawImage(image, 0, 0, d.width, d.height, null);
            } finally { g2.dispose(); }
        }

        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) { return 40; }
        @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return Math.max(40, (orientation == SwingConstants.VERTICAL ? visible.height : visible.width) - 40);
        }
        @Override public boolean getScrollableTracksViewportWidth() { return false; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }
}
