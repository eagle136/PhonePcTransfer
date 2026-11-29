package com.phonepctransfer.pc;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.Image;
import java.awt.MouseInfo;
import java.awt.RenderingHints;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JOptionPane;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JProgressBar;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

/**
 * Swing聊天窗口:左侧设备列表+右侧聊天。
 * - 设备列表:单击某项=切为当前对话设备(没连才发起一次连接,失败不自动重试,再点一次即可);已连接的多台各自亮绿点,互不影响;右键可改备注/IP或删除
 * - 聊天区只显示当前对话设备的往来——归属按消息自带的peerIp判定,A→B的内容不会出现在C的记录里
 * - 消息:自己发的靠右、收到的靠左
 * - 图片文件显示缩略图,点击全屏查看(双击1:1、拖动平移、右上角关闭)
 * - 自己发出且尚未完成的文件可"取消发送"(两端同步取消、都不显示)
 * - 文件/文件夹可直接拖进窗口:弹确认框→确认后发到当前对话设备(见FileDrop)
 * 关窗=隐藏到托盘(后台继续收发) */
public final class ChatWindow {

    static final int BUBBLE_MAX_W = 430;
    static final int DEVICE_PANEL_W = 200;
    /** UI 字体族：统一走 {@link Fonts#FAMILY}（优先宋体，缺失回退系统默认） */
    static final String UI_FONT = Fonts.FAMILY;

    /** 顶栏左右两侧的固定占位宽度（px）：两边等宽，中间「当前地址 ▼」才是窗口正中 */
    private static final int SIDE_SLOT = 80;

    final Link link;
    final Store store;

    // ==================== UI 事件泵 ====================
    // 网络线程只把事件丢进队列，EDT 一次消费一批、最后只做一次布局/重绘。
    // 批量传文件时，原来「每条消息 / 每 1% 进度都 invokeLater 一次，每次整泡重建 + revalidate + validate 置底」
    // 会把 EDT 淹在 O(N²) 的组件重建和布局里 ⇒ 窗口停在旧帧、大部分白屏。
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> uiQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
    private final java.util.concurrent.atomic.AtomicBoolean uiPumpScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean uiNeedLayout = false;
    private volatile boolean uiNeedPaint = false;
    private volatile boolean uiNeedScroll = false;
    private long lastScrollAtMs = 0L;
    private javax.swing.Timer scrollTimer;
    /** 会话重载代号：后台读盘返回后据此丢弃过期结果 */
    private int reloadSeq = 0;

    private CallManager call;
    /** 语音通话独立窗口（只在通话期间存在；视频通话走 VideoWindow，不经这里） */
    private VoiceCallWindow callWindow;
    /** 通话窗口刷新定时器（500ms：时长/状态；空闲时停止） */
    private javax.swing.Timer callTicker;

    final JFrame frame = new JFrame("手机电脑互传 — PC 端");
    final ChatBubbles bubbles = new ChatBubbles(this);
    final ChatDevices devices = new ChatDevices(this);

    public void refreshDevices() { devices.refreshDevices(); }

    /**
     * 展示「必须让用户看见」的提示（发送前校验失败等）。可能从任意后台线程调用 → 统一切 UI 线程。
     * 校验失败的语义是**取消本次传输**，所以这里用模态提示框，而不是只写日志。
     */
    public void notifyUser(final String text) {
        javax.swing.SwingUtilities.invokeLater(new Runnable() {
            @Override
            public void run() {
                JOptionPane.showMessageDialog(frame, text, "传输已取消",
                        JOptionPane.WARNING_MESSAGE);
            }
        });
    }

    // ==================== P4-5 配对覆盖层（应用内叠加窗口）====================
    /** 当前覆盖层里输入的 6 位码（重建面板时保留，避免每刷一次状态就清空） */
    private String pairInput = "";
    private String pairInputIp = "";

    /**
     * 显示/关闭配对覆盖层（glassPane，不弹出系统窗口）。
     * showCode=true → 显示 6 位码给对方读；false → 内置数字键盘输入对方显示的码；u=null → 关闭。
     */
    public void showPair(final Link.PairUi u) {
        javax.swing.SwingUtilities.invokeLater(new Runnable() {
            @Override
            public void run() {
                if (u == null) {
                    JPanel empty = new JPanel();
                    empty.setOpaque(false);
                    frame.setGlassPane(empty);
                    empty.setVisible(false);
                    pairInput = "";
                    pairInputIp = "";
                    return;
                }
                if (!u.ip.equals(pairInputIp)) {
                    pairInput = "";
                    pairInputIp = u.ip;
                }
                // 配对遮罩挂在 glassPane 上：窗口藏在托盘时用户根本看不到，
                // 等超时才消失 = 「没弹 PIN」。需要配对时先把主窗唤到前台。
                if (!frame.isVisible()) {
                    showWindow();
                }
                JPanel glass = new JPanel(new java.awt.GridBagLayout());
                glass.setOpaque(true);
                glass.setBackground(new Color(18, 20, 23));
                // 覆盖层自己吃掉所有点击，底下的聊天区不被误操作
                glass.addMouseListener(new java.awt.event.MouseAdapter() { });

                JPanel card = new JPanel();
                card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
                card.setBackground(Ui.SURFACE);
                card.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(Ui.BORDER),
                        BorderFactory.createEmptyBorder(18, 22, 18, 22)));

                JLabel title = new JLabel("设备配对");
                title.setFont(new Font(UI_FONT, Font.BOLD, 22));
                title.setForeground(Ui.TEXT_MAIN);
                title.setAlignmentX(Component.CENTER_ALIGNMENT);
                card.add(title);

                JLabel who = new JLabel("首次连接 " + (u.name.isEmpty() ? u.ip : u.name) + "，需要配对");
                who.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                who.setForeground(Ui.TEXT_SUB);
                who.setAlignmentX(Component.CENTER_ALIGNMENT);
                card.add(who);
                card.add(javax.swing.Box.createVerticalStrut(12));

                final JLabel display = new JLabel();
                display.setFont(new Font(Font.MONOSPACED, Font.BOLD, 30));
                display.setForeground(Ui.ACCENT);
                display.setAlignmentX(Component.CENTER_ALIGNMENT);

                if (u.showCode) {
                    JLabel tip = new JLabel("请把下面这 6 位配对码输入到对方设备");
                    tip.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                    tip.setForeground(Ui.TEXT_SUB);
                    tip.setAlignmentX(Component.CENTER_ALIGNMENT);
                    card.add(tip);
                    card.add(javax.swing.Box.createVerticalStrut(8));
                    display.setText(u.code.isEmpty() ? "-- -- --" : spacedCode(u.code));
                    card.add(display);
                } else {
                    JLabel tip = new JLabel("请输入对方设备上显示的 6 位配对码");
                    tip.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                    tip.setForeground(Ui.TEXT_SUB);
                    tip.setAlignmentX(Component.CENTER_ALIGNMENT);
                    card.add(tip);
                    card.add(javax.swing.Box.createVerticalStrut(8));
                    display.setText(pairInput.isEmpty() ? "------" : spacedCode(pairInput));
                    card.add(display);
                    card.add(javax.swing.Box.createVerticalStrut(10));

                    // 内置数字键盘 3×4：1-9、删除、0、确认——不依赖系统输入法/文本框
                    JPanel pad = new JPanel(new java.awt.GridLayout(4, 3, 6, 6));
                    pad.setOpaque(false);
                    pad.setAlignmentX(Component.CENTER_ALIGNMENT);
                    String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "删除", "0", "确认"};
                    for (final String k : keys) {
                        JButton b = new JButton(k);
                        b.setFont(new Font(UI_FONT, Font.BOLD, 16));
                        b.setFocusable(false);
                        if ("确认".equals(k)) {
                            b.setForeground(Ui.ACCENT);
                        }
                        b.addActionListener(new java.awt.event.ActionListener() {
                            @Override
                            public void actionPerformed(java.awt.event.ActionEvent e) {
                                if (u.done) {
                                    return;
                                }
                                if ("删除".equals(k)) {
                                    if (!pairInput.isEmpty()) {
                                        pairInput = pairInput.substring(0, pairInput.length() - 1);
                                    }
                                } else if ("确认".equals(k)) {
                                    if (pairInput.length() == 6) {
                                        link.submitPairCode(u.ip, pairInput);
                                    }
                                } else if (pairInput.length() < 6) {
                                    pairInput = pairInput + k;
                                }
                                display.setText(pairInput.isEmpty() ? "------" : spacedCode(pairInput));
                            }
                        });
                        pad.add(b);
                    }
                    card.add(pad);
                }

                if (u.message != null && !u.message.isEmpty()) {
                    card.add(javax.swing.Box.createVerticalStrut(10));
                    JLabel msg = new JLabel(u.message);
                    msg.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                    msg.setForeground(u.done && !u.ok ? new Color(0xD9534F) : Ui.TEXT_SUB);
                    msg.setAlignmentX(Component.CENTER_ALIGNMENT);
                    card.add(msg);
                } else if (!u.showCode && u.attemptsLeft > 0 && !u.done) {
                    card.add(javax.swing.Box.createVerticalStrut(8));
                    JLabel left = new JLabel("剩余 " + u.attemptsLeft + " 次机会");
                    left.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                    left.setForeground(Ui.TEXT_SUB);
                    left.setAlignmentX(Component.CENTER_ALIGNMENT);
                    card.add(left);
                }

                card.add(javax.swing.Box.createVerticalStrut(14));
                if (!u.done) {
                    JLabel note = new JLabel("取消只是关掉这个提示，连接会保留；下次点这台设备可重新配对");
                    note.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
                    note.setForeground(Ui.TEXT_SUB);
                    note.setAlignmentX(Component.CENTER_ALIGNMENT);
                    card.add(note);
                    card.add(javax.swing.Box.createVerticalStrut(8));
                }
                JPanel btns = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.CENTER, 10, 0));
                btns.setOpaque(false);
                JButton cancel = new JButton(u.done ? "关闭" : "取消");
                cancel.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
                cancel.setFocusable(false);
                cancel.addActionListener(new java.awt.event.ActionListener() {
                    @Override
                    public void actionPerformed(java.awt.event.ActionEvent e) {
                        if (u.done) {
                            showPair(null);
                        } else {
                            link.cancelPairing(u.ip);
                        }
                    }
                });
                btns.add(cancel);
                card.add(btns);

                glass.add(card);
                frame.setGlassPane(glass);
                glass.setVisible(true);
                frame.repaint();
            }
        });
    }

    /** 6 位码按 3+3 分组，读起来不容易串位 */
    private static String spacedCode(String code) {
        if (code == null) {
            return "";
        }
        if (code.length() <= 3) {
            return code;
        }
        return code.substring(0, 3) + " " + code.substring(3);
    }


    void setDeviceState(String text) { devices.setDeviceState(text); }
    final JPanel msgPanel = new JPanel();
    final JScrollPane scroll;
    /** 顶栏居中第 1 行：**当前对话设备**（备注优先，没有备注就显示 IP） */
    private final JLabel remarkLabel = new JLabel(" ");
    /** 顶栏居中第 2 行：连接状态（● 已连接 / ○ 未连接…），已连接时用绿字 */
    private final JLabel stateLine = new JLabel(" ");
    /**
     * ⚠️已不显示在任何界面上:左栏底部改成"只显示接收目录"一行后,这两条状态文案没有落点了。
     * 字段与setSub/setClipBuffer的调用点全部保留——它们只是写进一个不在组件树里的JLabel(无副作用、不会NPE) */
    final JLabel subLabel = new JLabel(" ");
    final JLabel clipLabel = new JLabel("剪贴板缓冲：（空）");
    /** 顶栏中段：**当前连接地址 + ▼**（挨在一起的一个紧凑整体，居中的就是它） */
    private final JButton addrBtn = new JButton("");
    /** 顶栏中段容器（BoxLayout Y_AXIS）：refreshHeader 改文案后要清它的尺寸缓存（见 refreshHeader 注释） */
    private final JPanel headerMid = new JPanel();
    /** headerMid 的 BoxLayout 引用（buildHeader 里赋值），供 refreshHeader 调 invalidateLayout */
    private BoxLayout headerMidLayout;
    /** 底部输入框（包内可见：ChatDevices.toggleTheme 切主题后要重套配色） */
    final JTextField input = new JTextField();


    /** 记录每条消息对应的组件，便于原地更新状态/进度/移除 */
    final List<String> mids = new ArrayList<String>();
    final List<JComponent> comps = new ArrayList<JComponent>();
    /** mid → 消息本体（v2.7：重试成功要把这条挪到最末并刷新 ts，得拿得到原对象） */
    final java.util.Map<String, Msg> bubbleMsgOf = new java.util.HashMap<String, Msg>();

    /** 上次发送文件所在的目录（下次打开选择器直接落在这里） */
    private File lastSendDir;

    /**
     * 聊天区当前展示的对端IP。
     * 与{@code link.selectedIp()}含义相同(点击设备时两者一起切),单独留一份是为了在不改动Link的前提下判断"这条消息该不该画进聊天区"——归属一律按消息自带的{@code peerIp}比对,A→B的内容永远不会落到C的界面里 */
    volatile String shownIp = "";

    /** 聊天区当前展示的对端 IP（供 FileDrop 等取「界面当前对话」做发送目标） */
    public String shownIp() {
        return shownIp == null ? "" : shownIp;
    }

    public ChatWindow(Link link, Store store) {
        this.link = link;
        this.store = store;

        // 消息区"三层叠加"契约(行为不变,这里把契约钉死在代码里,避免以后有人顺手把某层改成透明/重排导致圆角卡片漏底):
        //   第1层(最下)=消息框背景:msgPanel不透明+Ui.PAGE_BG(即本处两行)。它是整片聊天区的底色,也是圆角卡片四角透明处透出来的东西。
        //   第2层(中)=气泡圆角卡片本体:ChatBubbles.RoundedPanel.paintComponent里用透明PNG贴图CardSkin.paint(...)画(不透明JPanel才有意义,见第1层)。
        //   第3层(上)=文本/内容:气泡内的JTextArea/JLabel/进度条,由paintChildren在卡片绘制之后画(Swing固定顺序paint→paintBorder→paintChildren),所以内容永远压在卡片上,不需要调用方做z序处理。
        // 显式写setOpaque(true):JPanel默认本就是true,写出来只是把契约钉死(第2层的圆角透明像素依赖它来透出第1层底色)。
        msgPanel.setOpaque(true);
        msgPanel.setLayout(new BoxLayout(msgPanel, BoxLayout.Y_AXIS));
        msgPanel.setBackground(Ui.PAGE_BG);
        msgPanel.setBorder(BorderFactory.createEmptyBorder(10, 6, 10, 6));

        scroll = new JScrollPane(msgPanel);
        scroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        // 滚动区默认边框是LAF的浅色细线,深色主题下是一圈刺眼的白框
        // →显式换成主题分割线(MatteBorder:applyDark的重着色遍历认得它,切主题跟着换色)
        scroll.setBorder(BorderFactory.createMatteBorder(1, 1, 1, 1, Ui.DIVIDER));
        // 自定义滚动条：黑轨道 / 白箭头 / 绿滑块，条宽 12
        Ui.installScrollBar(scroll, 12);

        // Modern window chrome: undecorated + rounded + shadow + custom titlebar (see WindowChrome)
        frame.setUndecorated(true);
        frame.setBackground(new Color(0, 0, 0, 0));
        // contentPane must be non-opaque too, otherwise it paints an opaque rect over the transparent corners
        ((JPanel) frame.getContentPane()).setOpaque(false);

        JPanel content = new JPanel(new BorderLayout());
        content.add(devices.buildDevicePanel(), BorderLayout.WEST);

        JPanel main = new JPanel(new BorderLayout());
        main.add(buildHeader(), BorderLayout.NORTH);
        main.add(scroll, BorderLayout.CENTER);
        main.add(buildFooter(), BorderLayout.SOUTH);
        content.add(main, BorderLayout.CENTER);

        frame.setLayout(new BorderLayout());
        frame.add(WindowChrome.wrap(frame, content, () -> frame.setVisible(false)),
                BorderLayout.CENTER);

        frame.setSize(920 + WindowChrome.SHADOW * 2,
                      660 + WindowChrome.TITLE_H + WindowChrome.SHADOW * 2);
        frame.setMinimumSize(new Dimension(640 + WindowChrome.SHADOW * 2,
                                          420 + WindowChrome.TITLE_H + WindowChrome.SHADOW * 2));
        frame.setLocationByPlatform(true);
        // 窗口/任务栏图标 = 与安卓端同源的图标（多尺寸一起给，Windows 按需挑，缩放栏才不会糊）
        frame.setIconImages(AppIcon.renderSet());
        frame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                frame.setVisible(false);
            }
        });
        // 尺寸变化（最大化/还原/拖边）与从最小化恢复：透明分层窗口容易留旧帧，统一做一次整窗重绘。
        // 用 80ms 防抖：拖动窗口边缘时 componentResized 会连发几十次，逐次整窗重绘会掉帧。
        javax.swing.Timer[] resizeRepaint = new javax.swing.Timer[1];
        frame.addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override
            public void componentResized(java.awt.event.ComponentEvent e) {
                if (resizeRepaint[0] != null) {
                    resizeRepaint[0].stop();
                }
                resizeRepaint[0] = new javax.swing.Timer(80, ev -> forceFullRepaint());
                resizeRepaint[0].setRepeats(false);
                resizeRepaint[0].start();
            }
        });
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowDeiconified(WindowEvent e) {
                forceFullRepaint();
            }
        });

        // 启动默认选中"上次会话":不必等扫描/连接、也不必用户再点一次。
        // 必须在首帧前定好shownIp,否则左栏无高亮、聊天区空白。
        restoreLastConversation();
        reloadHistory();
        refreshDevices();

        // 网卡地址会随WiFi/网线开关变化(笔记本换网段是常事)⇒每5s对一次;
        // 内容没变refreshLocalIps会直接返回(不重建、不重绘)。javax.swing.Timer回调跑在EDT。
        // 顺带对一次"接收目录":设置页改完目录后左栏底部那行要跟着变(没变则同样直接返回)。
        javax.swing.Timer ipTicker = new javax.swing.Timer(5000, e -> {
            devices.refreshLocalIps();
            devices.refreshSaveDir();
        });
        ipTicker.setRepeats(true);
        ipTicker.start();

        // 拖放接收:根面板覆盖整窗(聊天区/设备列表/状态栏),输入框单独包一层
        //(JTextField自带处理器会把拖入的文件路径插成文本、还要管自己的复制粘贴,见FileDrop注释)
        FileDrop.install(frame.getRootPane(), frame, link, this);
        FileDrop.installWithFallback(input, frame, link, this);
    }



    /** 当前显示地址的组键快照(见[reopenConversationIfKeyChanged]) */
    private String shownKey = "";

    /**
     * 身份被识别后,如果当前会话的组键变了,重新打开这台设备的聊天界面。
     * 为什么需要:设备身份是握手/收到广播时才知道的。用户先看到的可能是一条以IP当组键的临时行(手工添加的地址);
     * 一旦对端自报deviceId,这行就被并进本机早已认识的那台设备——组键从`IP`变成`deviceId`。组键一变,历史文件(`<deviceId>.jsonl`)与待发队列读的都是另一份了:
     * 不重载就会停在旧组键读出来的空列表(或旧记录)上,看着像"聊天记录丢了"。
     * 这里只在真的换了身份时重载;首次装载(快照为空)交给各自的选中流程,避免重复读盘 */
    void reopenConversationIfKeyChanged() {
        String ip = shownIp;
        if (ip == null || ip.isEmpty()) {
            shownKey = "";
            return;
        }
        String k = convKey(ip);
        if (k.equals(shownKey)) {
            return;
        }
        boolean firstLoad = shownKey.isEmpty();
        shownKey = k;
        if (firstLoad) {
            return;
        }
        reloadHistory();
        if (store != null) {
            Store.Group g = currentGroup();
            if (g != null) {
                // 新提示用英文（用户定调：电脑端新加的部分不要用中文）
                setSub("Merged into \"" + g.displayName() + "\"");
            }
        }
    }

    /**
     * 启动默认选中"上次会话"。
     * <p>数据来源={@link Store#lastIp()}(用户最后一次点选的设备地址,落盘在config.json)。
     * 只做界面选中:左栏高亮+聊天区加载该设备历史;不在这里发起连接——启动扫描结束后的自动连接仍由PcMain负责,两者互不干扰(离线设备也能看到上次的记录)。
     * <p>认地址按设备组判:记录里的地址可能已换成同设备的另一个地址(换WiFi/网卡),此时用该组当前的地址,避免"上次那台设备还在,只是地址变了"被判成找不到。
     * 设备已被删除/从没选过⇒保持空选中(聊天区照旧显示未选设备的提示) */
    private void restoreLastConversation() {
        if (store == null) {
            return;
        }
        String last = store.lastIp();
        if (last == null || last.isEmpty()) {
            return;
        }
        Store.Group g = store.groupOfIp(last);
        if (g == null) {
            return;
        }
        String ip = (g.curIp != null && !g.curIp.isEmpty()) ? g.curIp : last;
        shownIp = ip;
        // 启动恢复的会话在首次连接结果出来之前不许被setState的自动跟随切走
        //(启动时它当然还没连上,否则第一台握手的设备会立刻把界面抢过去)
        restoredIp = ip;
        // 让链路侧也知道"当前目标是这台"——不连接,只对齐目标(发送前还会再对齐一次)
        link.selectTarget(ip, g.displayName());
        Log.i("启动恢复上次会话：" + g.displayName() + "（" + ip + "）");
    }

    /**
     * 启动恢复的"上次会话"地址(空=没恢复过)。
     * <p>用途:启动那一刻这台设备必然还没连上,而{@link #setState}的自动跟随判据是"当前显示设备没有健康会话⇒跟链路选中的那台"。不拦一下的话,第一台完成握手的设备会立刻把界面抢走,用户看到的仍是别人——与"启动默认选中上次会话"相反。
     * 用户点了任意设备({@link #switchConversation})后此标记清空,之后恢复常规跟随 */
    private volatile String restoredIp = "";

    /**
     * 切换当前对话设备:设为目标、按需连接一次、重载该设备的历史。
     * 只动这一台——其他设备的会话与聊天记录完全不受影响。
     * 同时记住"这台设备当前用哪个地址"(组当前地址,供顶栏地址菜单回显) */
    public void switchConversation(String ip, String label) {
        if (ip == null || ip.trim().isEmpty()) {
            return;
        }
        String v = ip.trim();
        shownIp = v;
        // 用户主动选了设备 → 启动恢复的保护到此结束，之后按链路状态正常跟随
        restoredIp = "";
        if (store != null) {
            store.setGroupCurIp(store.convKeyOf(v), v);
        }
        link.selectAndConnect(v, label);
        // 用户主动点设备/切地址 → 若这台还没配对就出示配对码（双端都不再随连接自动弹）
        link.requestPair(v);
        // 记住用户手动选中的设备，供下次启动扫描后自动连接一次（与安卓端 lastSelectedIp 对齐）
        store.setLastIp(v);
        reloadHistory();
        refreshDevices();
    }

    /**
     * 同设备多地址回落:请求的地址连不上、同一台设备的另一个地址连上了。
     * 把"当前对话地址"跟到真正连上的那个地址——否则顶栏与地址菜单回显的还是那个不通的地址,看着像"连上了又没连上"。EDT调用(由PcMain转过来) */
    void onGroupFallback(String requested, String actual) {
        if (actual == null || actual.isEmpty()) {
            return;
        }
        if (shownIp == null || shownIp.isEmpty() || shownIp.equals(requested)) {
            shownIp = actual;
            if (store != null) {
                store.setGroupCurIp(store.convKeyOf(actual), actual);
                store.setLastIp(actual);
            }
            refreshDevices();
            setSub("Connected via " + actual + " (another address of the same device)");
        }
    }

    /**
     * 点击"同IP的另一台设备"条目({@link Store.Group#alt}):先确认IP冲突,再切过去。
     * <p>同一个IP上出现两台设备时,本端只认先来的那台当活动设备(Store的活动设备/组键),后来者只是列表里的别名行。
     * 用户点别名行=想改用那台,但该地址的会话还握在别人手里——贸然切换会变成"界面显示A、收发其实给B"。
     * 所以先弹确认框:确认⇒断开该地址上的旧连接、把身份切换过去({@link Store#promoteDev})⇒再切对话 */
    void switchConflictDevice(final Store.Group g) {
        if (g == null || g.curIp == null || g.curIp.isEmpty()) {
            return;
        }
        final String ip = g.curIp;
        final String name = g.displayName();
        final String holder = link == null ? null : link.foreignPeerAt(ip, g.key);
        if (holder == null) {
            // 该地址上没有别的设备连着(旧连接已断/本来就没有)⇒直接把身份切过来
            if (store != null) {
                store.promoteDev(ip, g.key);
            }
            switchConversation(ip, name);
            return;
        }
        int opt = JOptionPane.showConfirmDialog(frame,
                "地址 " + ip + " 已被「" + holder + "」占用。\n"
                        + "是否断开它的连接，并切换到「" + name + "」？",
                "IP 冲突", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (opt != JOptionPane.YES_OPTION) {
            // 用户选了「否」：保持现状（不连、不切），只回一句提示
            setSub("IP conflict: " + ip + " is held by \"" + holder + "\"");
            return;
        }
        if (link != null) {
            link.disconnectAt(ip, g.key);
        }
        if (store != null) {
            store.promoteDev(ip, g.key);
        }
        switchConversation(ip, name);
        setSub("已切换到 " + name + "（" + ip + "）");
    }

    /**
     * 切换当前设备组使用的地址(顶栏地址菜单)。
     * 组=同一台设备:切到某个地址后若那个地址暂时连不上而同组的另一个地址已有会话,收发仍走已有会话(见Link.sessionByGroup),不会因为点错一个地址就丢了会话 */
    void switchGroupAddress(String key, String ip) {
        if (ip == null || ip.trim().isEmpty()) {
            return;
        }
        String v = ip.trim();
        if (store != null) {
            store.setGroupCurIp(key, v);
        }
        switchConversation(v, null);
        setSub("已切换到地址 " + v);
    }

    /**
     * 左栏状态行的短文案。
     * <p>"N台在线"这类在线数不再上界面(顶栏/左栏都不出现),只留"连没连上、连的是谁"。多设备同时在线是常态,数字对用户没有决策价值 */
    String stateShort() {
        switch (link.state()) {
            case CONNECTED:
                String p = link.selectedLabel();
                return "● " + (p == null || p.isEmpty()
                        ? (link.selectedIp().isEmpty() ? "已连接" : link.selectedIp()) : p);
            case CONNECTING:
                return "○ 连接中…";
            case IDLE:
                String note = link.peerLabel();
                return (note == null || note.isEmpty()) ? "○ 未连接（点设备连接）" : "○ " + note;
            default:
                return "○ 未运行";
        }
    }


    JLabel label(String text) {
        JLabel l = new JLabel(text);
        // 档位：常规 15（=发送文件按钮同档）
        l.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        return l;
    }

    JButton smallBtn(String text, java.awt.event.ActionListener l) {
        JButton b = new JButton(text);
        // 档位：常规 15（按钮=发送文件按钮同档）
        b.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        b.addActionListener(l);
        return Ui.secondary(b);
    }


    // ==================== 顶部 ====================

    /**
     * 顶栏(与安卓端HeaderBar同构):
     * <pre>
     * 设备备注 ················ 192.168.1.12 ▼ ······ [清空]
     *              ● 已连接
     * </pre>
     * - 左=设备备注(仅本机可见;没备注就留白,不回落广播名/IP)
     * - 中=当前连接地址+▼(紧凑整体;IPv6中间省略),点开可确认/切换本组用哪个地址
     * - 第二行=连接状态(居中)
     * 左栏与聊天区都没有收起功能:PC是一屏宽窗口,设备列表常驻。
     * 右端"清空"清的是当前对话设备(贴聊天区右上角顺手);"设置"在左栏顶部右侧小字;
     * "拉取手机剪贴板/推送剪贴板到手机"在设置页的"剪贴板"分区 */
    private JComponent buildHeader() {
        JPanel top = new JPanel(new BorderLayout(10, 0));
        top.setBackground(Ui.SURFACE);
        top.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, Ui.DIVIDER),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)));

        // 左:设备备注。装在一个固定宽度的容器里,右侧再放一个同宽空占位——
        // 左右等宽时中间那段(当前地址▼)才是窗口正中(否则会被左侧备注宽度推偏)。
        // 一律PLAIN,不用BOLD:宋体没有粗体字面,BOLD会被合成假粗(糊、字形走样),见Fonts注释
        // 档位:常规15(=发送文件按钮同档)
        remarkLabel.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        remarkLabel.setForeground(Ui.TEXT_MAIN);
        // JLabel的首选宽=FontMetrics.stringWidth(零容差),而真实墨迹比度量宽5~13%,长备注的末字会被label自己的右缘削掉。
        // 这里在右侧补8px空内边距当余量(与本工程其它省略预算的余量口径一致)。
        // 代价说明:这8px会算进leftBox的实际宽度,把中段地址整体右移一点点——这是既有"按备注实际宽度占位"模型的固有代价,
        // 刻意不引入新的居中模型(SIDE_SLOT固定宽度那套已废弃,别为了居中把它改回来)。
        remarkLabel.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        JPanel leftBox = new JPanel(new BorderLayout());
        leftBox.setOpaque(false);
        // leftBox 不设固定宽度，按备注文字实际宽度占位
        leftBox.add(remarkLabel, BorderLayout.WEST);
        top.add(leftBox, BorderLayout.WEST);
        // 右段:"清空"按钮——
        // 它清的就是"当前对话设备"的记录,贴着聊天区右上角才顺手。
        // 仍装在固定宽度的容器里、对齐EAST:左右等宽时中间那段(地址▼)才是窗口正中
        //(口径与安卓端HeaderBar一致,改宽度前先看上面SIDE_SLOT的注释)。
        JPanel rightBox = new JPanel(new BorderLayout());
        rightBox.setOpaque(false);
        // rightBox 不设固定宽度，按"清空"按钮实际宽度占位
        JButton clear = Ui.subtle(new JButton("清空"));
        // 档位：常规 15（=发送文件按钮同档）
        clear.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        clear.setToolTipText("清空与当前对话设备的聊天 / 文件传输记录（只清记录，已传的文件不删）");
        clear.addActionListener(e -> clearCurrentConversation());
        rightBox.add(clear, BorderLayout.EAST);
        top.add(rightBox, BorderLayout.EAST);

        headerMidLayout = new BoxLayout(headerMid, BoxLayout.Y_AXIS);
        headerMid.setLayout(headerMidLayout);
        headerMid.setOpaque(false);
        // 档位：常规 15（=发送文件按钮同档）
        stateLine.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        stateLine.setForeground(Ui.TEXT_SUB);
        stateLine.setAlignmentX(Component.CENTER_ALIGNMENT);
        stateLine.setHorizontalAlignment(javax.swing.SwingConstants.CENTER); // 拉满行宽后必须显式居中（JLabel 默认左对齐）
        // BoxLayout Y_AXIS沿X轴只给子组件max宽度,而JLabel的getMaximumSize()==pref(按FontMetrics度量)——实际渲染墨迹比度量宽5~12%(分数步进+抗锯齿),
        // 尾字就被label自己的右缘裁掉("●已连接"的"接"缺右半)。拉成满行宽+文字居中,墨迹永远落在label内部,度量误差就无所谓了。
        // ⚠高度不能写getPreferredSize().height:此刻组件还没进已显示的容器,UI delegate未安装,getPreferredSize()返回0×0⇒把行高钉成0(addrBtn零高被BoxLayout照单全收)。
        // 真实窗口里headerMid高度=两行pref之和(BorderLayout NORTH按pref定高),高度放开不会有拉伸;即便有富余,文字纵向也是居中的。
        stateLine.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        // 第一行：当前地址 + ▼（箭头常驻，点开可确认/切换本组用的是哪个地址）
        // 档位：常规 15（=发送文件按钮同档）
        addrBtn.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        addrBtn.setForeground(new Color(0x15, 0x65, 0xC0));
        addrBtn.setBorder(BorderFactory.createEmptyBorder());
        addrBtn.setContentAreaFilled(false);
        addrBtn.setFocusPainted(false);
        // 全局 ButtonUI = ModernButtonUI 后，顶栏地址按钮
        // 保持扁平蓝字+三角图标（不套灰卡、不被覆盖前景色）
        Ui.flat(addrBtn);
        addrBtn.setCursor(new java.awt.Cursor(java.awt.Cursor.HAND_CURSOR));
        addrBtn.setAlignmentX(Component.CENTER_ALIGNMENT);
        // 同 stateLine：JButton 的 max == pref，长地址省略后的墨迹仍可能比度量宽 → 拉满行宽
        //（高度同样放开，理由见上面 stateLine 的注释 —— 预 UI 阶段 pref 高度是 0）
        addrBtn.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        // 箭头放在**文字右侧**（Swing 默认是图标在左），并且用小三角图标而不是 "▼" 字形
        // —— 见 DownTriangle 的注释（默认字体没有合适字形，会渲染成小逗号）。
        addrBtn.setIcon(new DownTriangle(11, 6, new Color(0x15, 0x65, 0xC0)));
        addrBtn.setIconTextGap(8);
        addrBtn.setHorizontalTextPosition(javax.swing.SwingConstants.LEFT);
        addrBtn.setVisible(false);
        addrBtn.addActionListener(e -> showAddrMenu());
        headerMid.add(addrBtn);
        headerMid.add(stateLine);
        top.add(headerMid, BorderLayout.CENTER);

        // 语音通话在独立窗口(VoiceCallWindow):顶部不再放"正在通话<对方><时间>[挂断]"状态条
        return top;
    }

    /**
     * 刷新顶栏:左=当前设备的备注,中=当前地址▼+第二行连接状态。
     * 名字按用户定调只认备注(不像气泡署名那样回落到广播名);没备注就留白。
     * 地址那一行取设备组的curIp:同一设备换地址后这里跟着变(备注仍是同一个) */
    void refreshHeader() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::refreshHeader);
            return;
        }
        Store.Group g = currentGroup();
        // 左：备注（只认备注；没有就留一个空格占位，保证行高稳定）
        String remark = (g == null || g.remark == null) ? "" : g.remark;
        remarkLabel.setText(remark.isEmpty() ? " " : remark);
        // 中:当前地址+▼(箭头是按钮上的小三角图标,挨在地址右侧;见buildHeader)
        // IPv6中间省略,否则39字符会把中段撑满整行
        if (g != null && g.curIp != null && !g.curIp.isEmpty()) {
            addrBtn.setText(headerAddrText(g.curIp));
            addrBtn.setVisible(true);
        } else {
            addrBtn.setVisible(false);
        }
        stateLine.setText(headerState());
        // 已连接=绿字(深色主题下也够亮的绿),其余灰色(跟主题:浅色深灰/深色亮灰)
        stateLine.setForeground(link.state() == Link.State.CONNECTED
                ? new Color(0x1B, 0x7F, 0x3C) : Ui.TEXT_SUB);
        // ⚠️必须在这里清BoxLayout的尺寸缓存:
        // BoxLayout把子组件的min/pref/max缓存在xChildren/yTotal里,只在add/removeLayoutComponent时重建(checkRequests见yTotal!=null直接返回)。
        // 上面setText/setVisible改的是已存在子组件,不会触发重建——不清的话stateLine/addrBtn永远停在"首次布局"时的宽度(首次布局时stateLine还是初始空格≈6px、addrBtn不可见0px),文案变长后右端被裁切("已连接"显示不全就是这个)。
        // invalidateLayout把缓存字段置空,下一次布局pass按当前文案重建。
        headerMidLayout.invalidateLayout(headerMid);
    }

    /**
     * 顶栏当前地址的显示文案(与安卓端`IP_HEADER_BUDGET = 20`同口径):IPv4原样,IPv6中间省略。
     * IPv6最长39字符,直接铺开会把顶栏中段撑满整行、还在中文备注旁边显得很脏;
     * 缩成`2001:db8:…54:58c4:e458`这种头尾可见的写法——头段认网段前缀、尾段认接口ID,中间那截纯填充的十六进制没有信息量。完整地址在展开的地址列表里逐条可见。
     * 预算按像素给(粗体14px下≈130px≈18个字符),逐字符收紧直到放得下,这样换字体/换系统缩放都不会溢出 */
    private String headerAddrText(String ip) {
        FontMetrics fm = addrBtn.getFontMetrics(addrBtn.getFont());
        return ChatDevices.middleEllipsis(ip, fm, 130);
    }

    /**
     * 顶栏地址按钮右侧那枚小三角(▼)——画出来的,不靠字形。
     * 原因:直接写"▼"(U+25BC)在Windows默认Dialog字体下没有合适的字形,渲染出来是一个贴基线的小逗号状残迹,既不像箭头也看不出可点。
     * 用Graphics2D画一个9×6的实心三角,任何JVM/字体下都一样。(安卓端不存在这个问题:系统字体有完整的U+25BC字形,截图里是正常实心三角。) */
    private static final class DownTriangle implements Icon {
        private final int w;
        private final int h;
        private final Color color;

        DownTriangle(int w, int h, Color color) {
            this.w = w;
            this.h = h;
            this.color = color;
        }

        @Override
        public int getIconWidth() {
            return w;
        }

        @Override
        public int getIconHeight() {
            return h;
        }

        @Override
        public void paintIcon(Component comp, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.fillPolygon(
                    new int[] { x, x + w, x + w / 2 },
                    new int[] { y + 1, y + 1, y + h - 1 }, 3);
            g2.dispose();
        }
    }

    /**
     * 顶栏"地址▼"的弹出菜单:列出该设备全部地址,当前选中的那条高亮,点一个即切(会顺带连一次)。
     * 单地址设备也允许展开(只有一条,高亮它自己) */
    private void showAddrMenu() {
        Store.Group g = currentGroup();
        if (g == null) {
            return;
        }
        JPopupMenu pm = new JPopupMenu();
        // 档位：常规 15（=发送文件按钮同档）
        Font f = new Font(UI_FONT, Font.PLAIN, Ui.FS_STD);
        JMenuItem onItem = null;
        for (final String a : g.ips) {
            boolean on = a.equals(g.curIp);
            JMenuItem mi = new JMenuItem((on ? "● " : "○ ") + a
                    + (link.isDeviceConnected(a) ? "  已连接" : ""));
            // 当前项不靠假粗区分（宋体无粗体字面，见 Fonts），● + 下面的 ACCENT 色已足够
            mi.setFont(f);
            if (on) {
                // 高亮当前项:只记住引用,不立即设色——必须先过Ui.theme(pm)再设ACCENT,顺序反了高亮色会被theme的MENU_FG覆盖(与安卓端AddressMenu的主色口径一致)
                onItem = mi;
            }
            mi.addActionListener(x -> switchGroupAddress(g.key, a));
            pm.add(mi);
        }
        Ui.theme(pm);
        if (onItem != null) onItem.setForeground(Ui.ACCENT);   // 高亮必须放 theme 之后
        // addrBtn现在拉满headerMid行宽(见buildHeader),x=0会把菜单甩到页面最左;
        // 地址文字在按钮里是居中的⇒菜单也按按钮中心水平对齐(再钳回屏幕内)。
        int x = Math.max(0, (addrBtn.getWidth() - pm.getPreferredSize().width) / 2);
        pm.show(addrBtn, x, addrBtn.getHeight());
    }

    /** 顶栏第2行的连接状态(与安卓端HeaderBar第二行同一口径;不带在线数,见stateShort) */
    private String headerState() {
        switch (link.state()) {
            case CONNECTED:
                return "● 已连接";
            case CONNECTING:
                return "○ 正在连接…";
            case IDLE: {
                String note = link.peerLabel();
                return (note == null || note.isEmpty()) ? "○ 未连接（点设备连接）" : "○ " + note;
            }
            default:
                return "○ 未运行";
        }
    }

    private JButton makeBtn(String text, java.awt.event.ActionListener l) {
        JButton b = new JButton(text);
        // 档位：常规 15（=发送文件按钮同档）
        b.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        b.addActionListener(l);
        return b;
    }

    // ==================== 底部 ====================

    /**
     * 底部输入区:只有输入框+右侧三个按钮。
     * <p>底部那行小字("也可以直接把文件/文件夹拖进窗口——会先问一句…")已删:
     * 拖放本来就是直觉操作,拖进去自然有确认框,不需要在界面底部长期占一行说明 */
    private JComponent buildFooter() {
        JPanel bottom = new JPanel(new BorderLayout(6, 6));
        bottom.setBackground(Ui.SURFACE);
        bottom.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, Ui.DIVIDER),
                BorderFactory.createEmptyBorder(10, 10, 10, 10)));

        // 档位：常规 15（=发送文件按钮同档）
        input.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        Ui.field(input);
        // 右键菜单（复制/粘贴/剪切/删除/全选 + 撤销/重做）：不依赖 LAF 自带的文本菜单，鼠标也能用
        InputMenu.install(input);
        input.addActionListener(e -> sendInput());
        bottom.add(input, BorderLayout.CENTER);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 0));
        right.setOpaque(false);
        JButton send = Ui.primary(new JButton("发送"));
        // 档位：常规 15（=发送文件按钮同档）
        send.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        send.addActionListener(e -> sendInput());
        JButton call = Ui.secondary(new JButton("通话"));
        // 档位：常规 15（=发送文件按钮同档）
        call.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        call.addActionListener(e -> startCall());
        JButton file = Ui.secondary(new JButton("发送文件"));
        // 档位：常规 15（基准行，=发送文件按钮）
        file.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        file.addActionListener(e -> pickAndSendFile());
        right.add(send);
        right.add(call);
        right.add(file);
        bottom.add(right, BorderLayout.EAST);
        return bottom;
    }

    /**
     * 发送前的守卫:必须有"当前对话设备"。
     * 多设备模型下不再有"全局唯一连接",所以必须明确发给谁——没选就提示,不猜 */
    private boolean requireTarget() {
        if (shownIp == null || shownIp.isEmpty()) {
            setSub("先点左边一台设备，选好要发给谁");
            JOptionPane.showMessageDialog(frame, "请先在左边设备列表点一台设备，再发送。",
                    "还没选设备", JOptionPane.INFORMATION_MESSAGE);
            return false;
        }
        syncTargetToShown();
        return true;
    }

    /**
     * 发送前把链路的"当前目标"对齐到界面正在显示的对话(shownIp)。
     * <p>为什么需要:selectedIp与shownIp是双轨状态。启动自动连接多台设备时,{@code Link.onHello}会因"当前选中没有健康会话"把selectedIp拉回先握手的那台,
     * 而shownIp的跟随条件(见{@link #setState})在shownIp的设备也连着时不跟——两台都在线时很容易停在"界面显示B、链路指向A"。
     * 此后拖文件虽然用shownIp过闸,{@code link.sendFile/sendText}实际发的是selectedIp那台:消息归属按peerIp=A判定,气泡进不了正在显示的B的会话——表现就是"确认发送后聊天区毫无反应"。
     * <p>对齐方向:链路向界面看齐(shownIp是用户在界面上看到的真相),而不是把界面拽去链路那边——后者会造成"看着A却发给B"的错位感。
     * shownIp为空时反向兜底:直接采用链路的当前目标并补一次历史加载 */
    void syncTargetToShown() {
        String sel = link.selectedIp();
        if (shownIp == null || shownIp.isEmpty()) {
            if (sel != null && !sel.isEmpty() && !sel.equals(shownIp)) {
                shownIp = sel;
                reloadHistory();
                refreshDevices();
            }
            return;
        }
        if (sel.equals(shownIp)) {
            return;
        }
        Store.Group g = currentGroup();
        link.selectTarget(shownIp, g == null ? null : g.displayName());
    }

    private void sendInput() {
        String t = input.getText();
        if (t == null || t.trim().isEmpty()) {
            return;
        }
        if (!requireTarget()) {
            return;
        }
        input.setText("");
        // 发送即清撤销栈：否则右键「撤销」/ Ctrl+Z 会把刚发出去的文本又撤回到输入框，容易误发两遍
        InputMenu.resetUndo(input);
        link.sendText(t);
        link.syncNow();
    }

    /**
     * 发起语音通话(按钮触发)。已有通话时静默拒绝。
     * v2.7:先过数据流量确认闸门——PC恒不在数据网络,本机不弹框,但会发data_ask问对端(对端在数据网络下会先问它自己的用户)。
     * 确认在后台线程做(绝不能阻塞EDT),结果回到EDT再真正发起 */
    private void startCall() {
        if (!requireTarget()) {
            return;
        }
        if (call == null) {
            return;
        }
        final String ip = link.currentPeerIp();
        link.ensureDataConsentAsync(ip, DataConsent.KIND_VOICE, "语音通话", c -> {
            if (c == DataConsent.OK) {
                call.startOutgoing();
                return;
            }
            if (c == DataConsent.REMOTE_REFUSED) {
                appendCallRecord(ip, false, 0L, "对方拒绝了使用数据流量", true);
                setSub(DataConsent.peerRefusedText(DataConsent.KIND_VOICE));
                return;
            }
            if (c == DataConsent.REMOTE_TIMEOUT) {
                setSub(DataConsent.peerTimeoutText(DataConsent.KIND_VOICE));
                return;
            }
            setSub("设备未连接，无法发起通话");
        });
    }

    private void pickAndSendFile() {
        if (!requireTarget()) {
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选择要发送到手机的文件");
        if (lastSendDir != null && lastSendDir.isDirectory()) {
            fc.setCurrentDirectory(lastSendDir);
        }
        if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            File f = fc.getSelectedFile();
            if (f != null && f.isFile()) {
                lastSendDir = f.getParentFile();
                link.sendFile(f);
            }
        }
    }

    /** 发送整个文件夹:递归枚举成员,目录气泡聚合进度 */
    private void pickAndSendFolder() {
        if (!requireTarget()) {
            return;
        }
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle("选择要发送到手机的文件夹");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (lastSendDir != null && lastSendDir.isDirectory()) {
            fc.setCurrentDirectory(lastSendDir);
        }
        if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            File f = fc.getSelectedFile();
            if (f != null && f.isDirectory()) {
                lastSendDir = f.getParentFile();
                link.sendFolder(f);
            }
        }
    }

    // ==================== UI 事件泵（任何线程可投递，EDT 批量消费） ====================

    /** 投递一个 UI 事件；批量传输时同一批事件只触发一次布局/重绘 */
    void postUi(Runnable r) {
        if (r == null) {
            return;
        }
        uiQueue.add(r);
        scheduleUiPump();
    }

    void markUiLayout() {
        uiNeedLayout = true;
        uiNeedPaint = true;
    }

    void markUiPaint() {
        uiNeedPaint = true;
    }

    void markUiScroll() {
        uiNeedScroll = true;
    }

    private void scheduleUiPump() {
        if (uiPumpScheduled.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(this::drainUi);
        }
    }

    /**
     * 一次消费一批事件（最多 400 条 / 30ms，剩下的留给下一帧，保证鼠标键盘不被饿死），
     * 然后统一 revalidate + repaint + 置底。这样 EDT 的工作量与「消息条数」不再成正比，
     * 只与「帧数」成正比。
     */
    private void drainUi() {
        uiPumpScheduled.set(false);
        long deadline = System.currentTimeMillis() + 30L;
        int n = 0;
        Runnable r;
        while ((r = uiQueue.poll()) != null) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.w("UI 事件处理失败: " + t);
            }
            if (++n >= 400 || System.currentTimeMillis() > deadline) {
                break;
            }
        }
        boolean layout = uiNeedLayout;
        boolean paint = uiNeedPaint;
        boolean scroll = uiNeedScroll;
        uiNeedLayout = false;
        uiNeedPaint = false;
        uiNeedScroll = false;
        if (layout) {
            msgPanel.revalidate();
        }
        if (paint || layout) {
            msgPanel.repaint();
        }
        if (scroll) {
            scrollToBottomCoalesced();
        }
        if (!uiQueue.isEmpty()) {
            scheduleUiPump();
        }
    }

    /** 置底合并：最多 8Hz 做一次同步 validate；最后一条用 120ms 单发定时器兜底，保证一定落到底 */
    private void scrollToBottomCoalesced() {
        long now = System.currentTimeMillis();
        if (now - lastScrollAtMs >= 120L) {
            lastScrollAtMs = now;
            bubbles.scrollToBottom();
            return;
        }
        if (scrollTimer == null) {
            scrollTimer = new javax.swing.Timer(120, e -> {
                scrollTimer.stop();
                lastScrollAtMs = System.currentTimeMillis();
                bubbles.scrollToBottom();
            });
            scrollTimer.setRepeats(false);
        }
        scrollTimer.restart();
    }

    // ==================== 消息渲染 ====================

    /**
     * 按当前对话设备重载聊天区(切换设备时也走这里)。
     * 历史文件按对端分文件存(`history/<ip>.jsonl`),所以这里天然只读到一个设备的内容——A→B的消息不可能出现在C的记录里。待发队列同样按`peerIp`过滤
     * <p>读盘与 JSON 解析在后台线程做，EDT 只负责挂组件：批量传输/大历史下也不会把主界面顶死。
     */
    void reloadHistory() {
        if (store == null) {
            return;
        }
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::reloadHistory);
            return;
        }
        final String ip = shownIp;
        final int seq = ++reloadSeq;
        mids.clear();
        comps.clear();
        bubbleMsgOf.clear();
        msgPanel.removeAll();
        msgPanel.revalidate();
        msgPanel.repaint();
        if (ip == null || ip.isEmpty()) {
            return;
        }
        final Store st = store;
        Thread t = new Thread(() -> {
            List<Msg> pending = st.loadPending();
            List<java.util.Map<String, Object>> his = st.loadHistory(ip, 200);
            // 按ts排序:hsync补进来的旧消息是追加在文件尾部的,不排会跑到时间线最后
            his.sort(java.util.Comparator.comparingLong(
                    r -> Json.lng(r, "ts", 0L)));
            SwingUtilities.invokeLater(() -> applyReload(seq, ip, his, pending));
        }, "pp-reload");
        t.setDaemon(true);
        t.start();
    }

    /** 后台读盘结果落到界面（过期结果直接丢弃：读盘期间用户又切了会话） */
    private void applyReload(int seq, String ip, List<java.util.Map<String, Object>> his,
                             List<Msg> pending) {
        if (seq != reloadSeq || ip == null || !ip.equals(shownIp)) {
            return;
        }
        // 同一条消息可能同时出现在待发队列与历史里（重发成功后），mid 只画一次。
        // 初始集合带上「读盘期间已经挂到界面上的 mid」：否则那几条会被重复画一遍（读盘是异步的）。
        java.util.Set<String> seen = new java.util.HashSet<String>(mids);
        for (Msg m : pending) {
            // 未送达的主动消息也先显示出来(剪贴板不算消息,跳过;别的设备的待发不进本会话)。
            // 判据是设备(组键):条目可能是从这台设备的另一个地址排进去的。
            if (!Msg.KIND_CLIP.equals(m.kind) && sameDevice(m.peerIp, ip)
                    && !m.mid.isEmpty() && seen.add(m.mid)) {
                bubbles.addBubbleQuiet(m);
            }
        }
        for (java.util.Map<String, Object> r : his) {
            Msg m = new Msg();
            m.mid = Json.str(r, "mid", "");
            m.peerIp = Json.str(r, "peer", ip);
            m.dir = "SELF".equals(Json.str(r, "dir", "PEER")) ? Msg.DIR_SELF : Msg.DIR_PEER;
            m.kind = Json.str(r, "kind", Msg.KIND_TEXT);
            m.text = Json.str(r, "text", "");
            m.fileName = Json.str(r, "fileName", "");
            m.fileSize = Json.lng(r, "fileSize", 0L);
            m.filePath = Json.str(r, "filePath", "");
            m.ts = Json.lng(r, "ts", System.currentTimeMillis());
            m.status = Json.str(r, "status", Msg.ST_OK);
            m.isDir = Json.bool(r, "isDir", false);
            m.dirCount = Json.integer(r, "dirCount", 0);
            // 剪贴板同步不是「发消息」：早期版本写进历史的 CLIP 记录不再显示
            if (!Msg.KIND_CLIP.equals(m.kind) && !m.mid.isEmpty() && seen.add(m.mid)) {
                bubbles.addBubbleQuiet(m);
            }
        }
        msgPanel.revalidate();
        msgPanel.repaint();
        bubbles.scrollToBottom();
    }

    /** 枚举一台设备的全部历史+待发 mid，并分出需要跨端删除的文本/图片。调用时必须尚未解绑。 */
    private void collectConversationMids(String ip, List<String> allMids, List<String> syncMids) {
        final java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<String>();
        if (store == null) {
            return;
        }
        for (java.util.Map<String, Object> r : store.loadHistory(ip, Integer.MAX_VALUE)) {
            String mid = Json.str(r, "mid", "");
            if (mid.isEmpty() || !seen.add(mid)) {
                continue;
            }
            allMids.add(mid);
            if (LinkHsync.hsyncSyncable(r)) {
                syncMids.add(mid);
            }
        }
        for (Msg m : store.loadPending()) {
            if (m == null || m.mid == null || m.mid.isEmpty() || !sameDevice(m.peerIp, ip)) {
                continue;
            }
            if (!seen.add(m.mid)) {
                continue;
            }
            allMids.add(m.mid);
            if (ChatBubbles.syncableKind(m)) {
                syncMids.add(m.mid);
            }
        }
    }

    /**
     * 清空当前会话的全部聊天/文件传输记录(确认后执行)。
     * <p>做法是"逐条删除",不是把历史文件整删:把本会话(含该设备的全部地址,历史按组键存)里每一条记录的mid捞出来,
     * 走{@link Link#deleteMessages}逐条清掉历史/待发/气泡,其中文本+图片还要把mid打成`msg_del`发给对端——对方也删掉之后,双方mids清单里都没有它,下次连接hsync自然补不回来。
     * 只删本机历史文件的旧做法会在对端上线对账时把整段聊天补回来。
     * <p>边界:文件/文件夹/剪贴板/通话记录**只删本机**(协议§4.7,不跨端传删除,也永不被hsync补回);已落盘的实际文件一律不动。
     * **对端离线时**删除命令发不出去,文本/图片下次连接可能被补回——这种情况会明确弹窗告知(不能假装清干净了) */
    void clearCurrentConversation() {
        if (shownIp == null || shownIp.isEmpty()) {
            // 提示必须用弹窗——光写状态行用户看不到,按了"清空"会像"没反应"。(按钮就在聊天区右上角,没选设备时最容易被顺手点到。)
            JOptionPane.showMessageDialog(frame,
                    "请先在左侧设备列表点一台设备，再清空消息。",
                    "还没选设备", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (link.hasActiveTransfer(shownIp)) {
            JOptionPane.showMessageDialog(frame,
                    "该设备还有传输任务进行中，等传输结束后再清空。",
                    "清空消息", JOptionPane.WARNING_MESSAGE);
            return;
        }
        final String ip = shownIp;
        final String name = bubbles.peerName(ip);

        // ①先枚举要清的mid(历史全量+待发),并分出"参与删除同步"的那部分(文本+图片)。
        //    历史按组键存⇒同一台设备的另一个地址的往来也在同一份文件里,一并清掉。
        final List<String> allMids = new ArrayList<String>();
        final List<String> syncMids = new ArrayList<String>();
        collectConversationMids(ip, allMids, syncMids);

        // ②对端能不能收到删除命令(在线+支持hd)——直接决定提示语,不能含糊
        final boolean canNotify = link.canSendMsgDel(ip);
        int opt = JOptionPane.showConfirmDialog(frame,
                "清空与 " + name + " 的 " + allMids.size() + " 条记录？\n"
                        + "（逐条删除：文本和图片会同时通知对方一起删除，"
                        + "已传输落盘的文件不会被删）\n\n"
                        + (canNotify
                                ? "对方在线，会一起清掉。"
                                : "注意：对方当前不在线，本次只清本机 —— "
                                        + "对方上线后这些文本/图片可能被同步回来。"),
                "清空消息", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (opt != JOptionPane.OK_OPTION) {
            return;
        }

        // ③逐条执行删除(本地一次清完+一条/多条msg_del发出去)
        int notified = allMids.isEmpty() ? 0 : link.deleteMessages(ip, allMids, syncMids);
        // 缩略图缓存随记录一起清(缓存文件不是用户文件,删了也只影响重新加载速度)
        for (String mid : allMids) {
            File th = bubbles.thumbCacheFile(mid);
            if (th.exists()) {
                th.delete();
            }
        }
        reloadHistory();
        setSub("已清空与 " + name + " 的 " + allMids.size() + " 条记录（通知对方 "
                + notified + " 条）");
        // 没通知到对端就必须说清楚:否则用户以为清干净了,下次连上又冒出来
        if (!syncMids.isEmpty() && notified == 0) {
            JOptionPane.showMessageDialog(frame,
                    "已清掉本机的 " + allMids.size() + " 条记录。\n\n"
                            + "但对方不在线（或不支持删除同步），这 " + syncMids.size()
                            + " 条文本/图片的删除命令没能发出去 ——\n"
                            + "对方下次连上时，它们可能被历史同步补回来。\n"
                            + "要彻底清掉，请在对端在线时再清空一次。",
                    "清空消息", JOptionPane.WARNING_MESSAGE);
        }
    }

    /**
     * 删除整台设备：先在身份绑定仍有效时清会话并通知在线对端，再删地址与绑定。
     * 否则对方仍在线时，重新发现并点击设备会由 hsync 把旧文本/图片补回来。
     */
    void deleteDevice(final Store.Group g) {
        if (g == null || g.curIp == null || g.curIp.isEmpty()) {
            return;
        }
        final String ip = g.curIp;
        final boolean clearSelection = sameDevice(shownIp, ip);
        final boolean clearRemembered = g.ips.contains(store.lastIp());
        final List<String> allMids = new ArrayList<String>();
        final List<String> syncMids = new ArrayList<String>();
        collectConversationMids(ip, allMids, syncMids);

        int notified = allMids.isEmpty() ? 0 : link.deleteMessages(ip, allMids, syncMids);
        // loadHistory 对超大文件有读取窗口；删整台设备必须整文件清掉，不能只清本次枚举到的行。
        store.clearConversation(ip);
        for (String mid : allMids) {
            File th = bubbles.thumbCacheFile(mid);
            if (th.exists()) {
                th.delete();
            }
        }
        for (String addr : g.ips) {
            store.removePeer(addr);
        }
        store.setGroupRemark(g.key, "");
        if (clearSelection) {
            shownIp = "";
            shownKey = "";
            restoredIp = "";
        }
        if (clearRemembered) {
            store.setLastIp("");
        }
        reloadHistory();
        refreshDevices();
        setSub("Deleted " + g.displayName() + " (notified peer to remove "
                + notified + " text/image messages)");
    }

    public void onMessageAdded(final Msg m) {
        postUi(() -> {
            // 归属不明的消息直接丢弃,绝不画进当前会话。
            // 判据一律是组键(=对端deviceId),不是IP字符串:同一台设备的另一个地址(换网卡/热点)属于同一份会话。
            // ⚠️空peerIp不能当"非本设备"放行——谁发的都往当前打开的会话里塞。
            //    触发场景很常见:B发来一个文件(file_meta那条气泡原本漏了peerIp),你正开着A的会话⇒文件气泡出现在A里,看着就是"不同设备的聊天混在一起"。
            //    漏peerIp的源头已各自补上,这里再兜一道:归属不明的消息宁可不显示,也不能串台(PcMain会先用mid反查一遍归属再送过来)。
            if (m.peerIp == null || m.peerIp.isEmpty()) {
                Log.i("归属不明的消息不显示（mid=" + m.mid + "）");
                return;
            }
            if (!sameDevice(m.peerIp, shownIp)) {
                return;
            }
            if (mids.contains(m.mid)) {
                return;
            }
            bubbles.addBubbleQuiet(m);
            markUiLayout();
            markUiScroll();
        });
    }

    public void onMessageUpdated(final Msg m) {
        postUi(() -> {
            int idx = mids.indexOf(m.mid);
            if (idx < 0) {
                // 该mid还没有气泡。两种来路:①接收中的气泡被一次reloadHistory清掉了(还没写进历史、只在界面上的在途气泡,如file_meta刚落下的那条),
                // ②历史里本来就没有这条。以前这里直接return,于是"文件接收完成"的更新被彻底丢弃——表现就是必须再切一次会话才看得到那张图。
                // ⚠️补建的前提是归属确定:空peerIp不当foreign,否则别的设备的传输进度/完成帧会凭空补出一个气泡到当前会话里。
                //    现在空peerIp一律不补建(PcMain会先用mid反查归属,查得到就带上了)。
                boolean unknown = m.peerIp == null || m.peerIp.isEmpty();
                boolean foreign = !unknown && !sameDevice(m.peerIp, shownIp);
                boolean noBody = (m.fileName == null || m.fileName.isEmpty())
                        && (m.text == null || m.text.isEmpty());
                if (unknown || foreign || noBody) {
                    return;
                }
                bubbles.addBubbleQuiet(m);
                markUiLayout();
                markUiScroll();
                return;
            }
            // 记住最新状态（重试/移动时要拿得到最新的 text/status）
            Msg cur = bubbleMsgOf.get(m.mid);
            // 纯进度帧（批量传输里的绝大多数帧）：气泡结构没变，只原地改进度条，不重建组件。
            // 原来每 1% 都整泡重建 + 全量 revalidate，几百个文件并行时 EDT 直接跑不完。
            // 判据：状态仍是 SENDING、百分比在途，且文本/文件名/路径与当前气泡完全一致（结构不会变）。
            if (cur != null
                    && m.progress >= 0 && m.progress < 100
                    && Msg.ST_SENDING.equals(m.status) && Msg.ST_SENDING.equals(cur.status)
                    && (m.text == null || m.text.isEmpty() || m.text.equals(cur.text))
                    && (m.fileName == null || m.fileName.isEmpty() || m.fileName.equals(cur.fileName))
                    && (m.filePath == null || m.filePath.isEmpty() || m.filePath.equals(cur.filePath))) {
                if (ChatBubbles.updateBarValue(m.mid, m.progress)) {
                    cur.progress = m.progress;
                    markUiPaint();
                    return;
                }
                // 没有可原地更新的进度条（气泡初始未画条）→ 落到下面的重建分支
            }
            if (cur != null) {
                if (m.text != null && !m.text.isEmpty()) {
                    cur.text = m.text;
                }
                cur.status = m.status;
                cur.progress = m.progress;
                if (m.fileName != null && !m.fileName.isEmpty()) {
                    cur.fileName = m.fileName;
                }
                if (m.filePath != null && !m.filePath.isEmpty()) {
                    cur.filePath = m.filePath;
                }
                if (m.peerIp != null && !m.peerIp.isEmpty()) {
                    cur.peerIp = m.peerIp;
                }
            }
            JComponent old = comps.get(idx);
            // ⚠必须用合并后的cur重建,不能用更新帧m:
            // 发送链路的进度/完成帧不带filePath(见LinkSend的状态帧构造),
            // 拿m重建会让localFileOf落空⇒图片缩略图消失、[图片]退化为[文件],只有切换会话(reloadHistory从历史读回filePath)才能恢复。
            JComponent fresh = bubbles.bubble(cur != null ? cur : m, true);
            msgPanel.remove(old);
            msgPanel.add(fresh, idx);
            comps.set(idx, fresh);
            markUiLayout();
        });
    }

    /** 一条消息被移除（文件被任一方取消）——从聊天区摘掉，两端都不再显示 */
    public void onMessageRemoved(String mid) {
        postUi(() -> {
            int idx = mids.indexOf(mid);
            if (idx < 0) {
                return;
            }
            JComponent c = comps.get(idx);
            msgPanel.remove(c);
            mids.remove(idx);
            comps.remove(idx);
            bubbleMsgOf.remove(mid);
            markUiLayout();
            // 缩略图缓存随消息一起清理，避免堆积（删文件走后台，不占 EDT）
            final File th = bubbles.thumbCacheFile(mid);
            if (th.exists()) {
                Thread t = new Thread(() -> {
                    if (!th.delete()) {
                        th.deleteOnExit();
                    }
                }, "pp-thumb-del");
                t.setDaemon(true);
                t.start();
            }
        });
    }

    /**
     * 一条消息在时间线上被移到"最新一条"(v2.7):把它的气泡摘下来重新挂到末尾,
     * 并刷新ts(历史按ts排序,重载后才不会又跳回原位) */
    public void onMessageMoved(String mid) {
        postUi(() -> {
            int idx = mids.indexOf(mid);
            if (idx < 0) {
                return;
            }
            JComponent c = comps.remove(idx);
            mids.remove(idx);
            msgPanel.remove(c);
            if (c instanceof JComponent) {
                // 气泡里带 msg 对象：重新构造一个带新 ts 的气泡（沿用原消息内容）
                Msg old = bubbleMsgOf.get(mid);
                if (old != null) {
                    old.ts = System.currentTimeMillis();
                    if (store != null) {
                        // 历史写入已异步化（Store.appendHistory 只入队），这里不再占 EDT 的磁盘时间
                        store.appendHistory(old.peerIp, old.toJson());
                    }
                    c = bubbles.bubble(old, false);
                }
            }
            mids.add(mid);
            comps.add(c);
            msgPanel.add(c);
            markUiLayout();
            markUiScroll();
        });
    }

    /** 历史同步(hsync)补齐完成:重载当前对话(reloadHistory已按ts排序) */    public void onHsyncApplied(String ip, int count) {
        SwingUtilities.invokeLater(() -> {
            // 比较用组键:补齐可能发生在同一台设备的另一个地址上
            if (count > 0 && ip != null && sameDevice(ip, shownIp)) {
                reloadHistory();
                setSub("历史同步：已从对端补齐 " + count + " 条");
            }
        });
    }

    public void setState(final String text, final String sub) {
        SwingUtilities.invokeLater(() -> {
            // text=连接状态文案(PcMain给的)⇒现在落到左栏;顶栏第1行是设备名、第2行是状态
            setDeviceState(text);
            setSub(sub);
            // 链路侧自动选中了设备(首台连上/当前选中没有健康会话时跟随)而界面没跟⇒切过去。
            // 例外:启动恢复的"上次会话"还没连上时不许抢(见restoredIp注释)。
            String t = link.selectedIp();
            boolean restoring = !restoredIp.isEmpty() && restoredIp.equals(shownIp)
                    && !link.isDeviceConnected(shownIp);
            if (!restoring && t != null && !t.isEmpty() && !t.equals(shownIp)
                    && (shownIp == null || shownIp.isEmpty() || !link.isDeviceConnected(shownIp))) {
                shownIp = t;
                reloadHistory();
            }
            refreshDevices();
        });
    }

    // ==================== 设备分组（同一 deviceId 的多个地址 = 一台设备） ====================

    /** 会话组键（对端 deviceId；未知设备回退 IP） */
    String convKey(String ip) {
        if (store == null || ip == null || ip.isEmpty()) {
            return ip == null ? "" : ip;
        }
        return store.convKeyOf(ip);
    }

    /** 两个地址是否属于同一台设备（组键相等） */
    private boolean sameDevice(String ip1, String ip2) {
        if (ip1 == null || ip1.isEmpty() || ip2 == null || ip2.isEmpty()) {
            return false;
        }
        if (ip1.equals(ip2)) {
            return true;
        }
        String k1 = convKey(ip1);
        return !k1.isEmpty() && k1.equals(convKey(ip2));
    }

    /** 当前对话设备所属的组（未选中/找不到返回 null） */
    Store.Group currentGroup() {
        if (store == null || shownIp == null || shownIp.isEmpty()) {
            return null;
        }
        return store.groupOfIp(shownIp);
    }

    public void setSub(String sub) {
        SwingUtilities.invokeLater(() -> subLabel.setText(
                ChatDevices.wrapHtml(sub == null ? " " : sub, DEVICE_PANEL_W - 44)));
    }

    public void setClipBuffer(String text) {
        SwingUtilities.invokeLater(() -> clipLabel.setText(ChatDevices.wrapHtml(
                "剪贴板缓冲（只留最新一条）：" + (text == null || text.isEmpty()
                        ? "（空）" : Texts.preview(text, 40) + "  [" + text.length() + " 字]"),
                DEVICE_PANEL_W - 44)));
    }

    /** 首次显示窗口（= 冷启动）：显示后补一次置底，让恢复的会话落在最新一条上 */
    private boolean firstShow = true;

    /**
     * 「窗口从隐藏变成显示」时的回调（PcMain 挂上来做一次局域网补扫）。
     * 冷启动那一次不触发 —— 启动闸门自己会扫描，别重复。
     */
    Runnable onWindowShown;

    public void showWindow() {
        // 统一在 EDT 上做：托盘 MouseEvent 可能来自 AWT 自己的线程，直接 setVisible 会撞锁
        Runnable show = () -> {
            boolean wasHidden = !frame.isVisible();
            // 最小化过：先还原成普通态，否则只闪一下任务栏、窗口不出来
            if ((frame.getExtendedState() & java.awt.Frame.ICONIFIED) != 0) {
                frame.setExtendedState(java.awt.Frame.NORMAL);
            }
            frame.setVisible(true);
            ensureOnScreen();
            frame.toFront();
            frame.requestFocusInWindow();
            Log.i("showWindow: visible=" + frame.isVisible() + " state=" + frame.getExtendedState()
                    + " bounds=" + frame.getBounds());
            // 透明窗口（PERPIXEL_TRANSLUCENT + 自绘外壳）在 Windows 上偶发「首帧没刷出去」：
            // 整窗一片白/空，鼠标划到哪才重画哪。show 之后强制整窗重绘一次兜住这种脏帧。
            forceFullRepaint();
            if (!firstShow && wasHidden && onWindowShown != null) {
                try {
                    onWindowShown.run();
                } catch (Throwable t) {
                    Log.w("窗口显示后补扫失败: " + t);
                }
            }
            // Windows 前台锁兜底：setVisible+toFront 常被系统拦掉（只闪任务栏，窗口仍压在后面，
            // 表现就是"点了没反应"）。下一轮 EDT 里若仍未拿到焦点，用一次"短暂置顶"把窗口拎到最前，
            // 再撤掉置顶 —— 不改变用户可见的置顶状态。
            SwingUtilities.invokeLater(() -> {
                if (!frame.isVisible() || frame.isFocused()) {
                    return;
                }
                frame.setAlwaysOnTop(true);
                frame.toFront();
                frame.requestFocusInWindow();
                SwingUtilities.invokeLater(() -> frame.setAlwaysOnTop(false));
                Log.i("showWindow: 前台锁兜底，已置顶脉冲一次");
            });
            if (firstShow) {
                firstShow = false;
                // 构造期窗口还没显示,布局/滚动条的视口尺寸都不可靠⇒那一次scrollToBottom落不住。
                // 真正可见之后再置底一次(只做首次;之后用户从托盘唤起时保持他原来的滚动位置)。
                bubbles.scrollToBottom();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            show.run();
        } else {
            SwingUtilities.invokeLater(show);
        }
    }

    /** 整窗强制重绘的「补帧」定时器（同一时刻只保留一个，避免拖动窗口时堆积） */
    private javax.swing.Timer fullRepaintSweep;

    /**
     * 整窗强制重绘（含布局失效）。
     *
     * <p>为什么要显式做：本窗是「无边框 + 全透明背景 + 自绘圆角外壳」的分层窗口
     * （JFrame.setBackground(alpha=0)），Windows 上偶发首帧/还原后只合成一部分 ——
     * 现象就是整片白或整片空、鼠标划过哪里哪里才正常。整窗 invalidate + repaint 把脏区
     * 一次性推给 RepaintManager，再补两帧（下一轮 EDT + 350ms 后）保证真的走到系统 present。
     */
    private void forceFullRepaint() {
        if (!frame.isDisplayable()) {
            return;
        }
        frame.invalidate();
        frame.validate();
        frame.repaint();
        frame.getRootPane().repaint();
        SwingUtilities.invokeLater(() -> {
            if (!frame.isDisplayable()) {
                return;
            }
            frame.repaint();
            frame.getRootPane().repaint();
            if (frame.getContentPane() != null) {
                frame.getContentPane().repaint();
            }
        });
        if (fullRepaintSweep != null) {
            fullRepaintSweep.stop();
        }
        fullRepaintSweep = new javax.swing.Timer(350, ev -> {
            if (frame.isDisplayable()) {
                frame.repaint();
                frame.getRootPane().repaint();
            }
        });
        fullRepaintSweep.setRepeats(false);
        fullRepaintSweep.start();
    }

    /**
     * 窗口落在屏幕外就挪回主屏中央。
     * <p>为什么:显示器布局会变(拔掉副屏/换分辨率/远程桌面退出),窗口之前记住的位置可能整块落在不存在的区域,
     * 之后再 setVisible(true) 就是"窗口打开了但谁也看不见"——用户侧同样表现为"点不开"。
     */
    private void ensureOnScreen() {
        java.awt.Rectangle b = frame.getBounds();
        java.awt.GraphicsEnvironment ge = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment();
        boolean onScreen = false;
        for (java.awt.GraphicsDevice d : ge.getScreenDevices()) {
            if (d.getDefaultConfiguration().getBounds().intersects(b)) {
                onScreen = true;
                break;
            }
        }
        if (onScreen) {
            return;
        }
        java.awt.Rectangle usable = ge.getMaximumWindowBounds();
        frame.setLocation(usable.x + Math.max(0, (usable.width - b.width) / 2),
                          usable.y + Math.max(0, (usable.height - b.height) / 2));
        Log.i("窗口原位置在屏幕外 " + b + "，已归位到 " + frame.getLocation());
    }

    // ==================== 语音通话 UI ====================

    /** 注入通话状态机（PcMain 装配）。 */
    public void setCallManager(CallManager c) {
        this.call = c;
        c.setListener(new CallManager.Listener() {
            @Override
            public void onStateChanged(CallManager.State state, String peerIp, String peerName) {
                SwingUtilities.invokeLater(() -> refreshCallBanner());
            }

            @Override
            public void onIncomingCall(String peerIp, String peerName, boolean video) {
                SwingUtilities.invokeLater(() -> showIncomingDialog(peerIp, peerName, video));
            }

            @Override
            public void onMediaNotice(String text) {
                // 2.9 / S23的UI提示:只落状态文案,不做任何切换动作(I17)。
                // setSub自己invokeLater,所以这里可以直接在网络/看门狗线程上调。
                setSub(text);
            }

            @Override
            public void onCallEnded(String peerIp, String reason) {
                SwingUtilities.invokeLater(() -> {
                    refreshCallBanner();
                    setSub("通话结束：" + reason);
                });
            }

            @Override
            public void onCallEnded(String peerIp, String reason, boolean video,
                                    long durationMs, boolean outgoing) {
                SwingUtilities.invokeLater(() -> {
                    refreshCallBanner();
                    setSub("通话结束：" + reason);
                    // v2.7:语音/视频通话以消息方式留痕(时长/拒绝原因),与Android端同构
                    appendCallRecord(peerIp, video, durationMs, reason, outgoing);
                });
            }
        });
    }

    /**
     * 记一条通话记录消息(v2.7)。
     * 文本两种形态:通过话⇒"语音通话 00:12";没接通⇒"语音通话 对方拒绝"。
     * 只记本机(hsync只对账文本与图片,通话记录不跨端同步) */
    public void appendCallRecord(String peerIp, boolean video, long durationMs,
                                 String reason, boolean outgoing) {
        if (peerIp == null || peerIp.isEmpty()) {
            return;
        }
        Msg m = new Msg();
        m.mid = java.util.UUID.randomUUID().toString().replace("-", "");
        m.peerIp = peerIp;
        m.dir = outgoing ? Msg.DIR_SELF : Msg.DIR_PEER;
        m.kind = Msg.KIND_CALL;
        String label = video ? "视频通话" : "语音通话";
        m.text = (durationMs >= 1000L) ? (label + " " + formatDuration(durationMs))
                : (label + " " + (reason == null ? "" : reason));
        m.ts = System.currentTimeMillis();
        m.status = Msg.ST_OK;
        if (store != null) {
            store.appendHistory(m.peerIp, m.toJson());
        }
        onMessageAdded(m);
    }

    /** 通话时长文案：不足 1 小时用 mm:ss，超过用 h:mm:ss */
    public static String formatDuration(long ms) {
        long total = Math.max(0L, ms / 1000L);
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        long s = total % 60L;
        return (h > 0) ? String.format("%d:%02d:%02d", Long.valueOf(h), Long.valueOf(m), Long.valueOf(s))
                : String.format("%02d:%02d", Long.valueOf(m), Long.valueOf(s));
    }

    /**
     * 按通话状态刷新语音通话独立窗口(VoiceCallWindow);无通话时关闭窗口。
     * 视频通话走VideoWindow(PcMain创建),这里直接忽略 */
    private void refreshCallBanner() {
        CallManager.State st = call == null ? CallManager.State.IDLE : call.state();
        // 来电振铃阶段(INCOMING)不开通话页:屏幕上只应有"来电"那一个弹窗(接听语音/视频不得同时弹两个窗口,同意后才显示通话页面)。
        // 用户点"接听"⇒状态转TALKING⇒下一次刷新才把通话页建出来。
        // 视频来电的通话页是VideoWindow(CallManager在TALKING后才open),这里只管语音窗。
        if (st == CallManager.State.IDLE || st == CallManager.State.INCOMING
                || call.isVideoMode()) {
            closeCallWindow();
            return;
        }
        String name = displayNameOf(call.peerIp(), call.peerName());
        String ip = call.peerIp();
        if (callWindow == null) {
            callWindow = VoiceCallWindow.open(frame, name);
            // 新建即按状态摆好：呼叫中是「呼叫提示」，不显示计时区
            callWindow.setShowTimer(st == CallManager.State.TALKING);
            callWindow.setActions(() -> {
                if (call != null) {
                    call.hangup();
                }
            });
        }
        callWindow.setPeer(name, ip);
        if (st == CallManager.State.TALKING) {
            // 已接通 → 切为完整通话页（出现计时）
            callWindow.setShowTimer(true);
            // 带内档要在界面上看得见是降级(不是只进日志)。
            // 读的是CallManager的降级标志位,不是tier。
            callWindow.setStatus(call.mediaDowngraded()
                    ? "通话中（媒体降级：走消息通道）" : "通话中");
            callWindow.setElapsed(call.elapsedMs());
            if (callTicker == null) {
                callTicker = new javax.swing.Timer(500, e -> {
                    if (call != null && call.state() == CallManager.State.TALKING
                            && !call.isVideoMode() && callWindow != null) {
                        callWindow.setElapsed(call.elapsedMs());
                    }
                });
            }
            callTicker.start();
        } else {
            // 呼出中(呼叫提示):只显示"正在呼叫…",不显示计时
            callWindow.setShowTimer(false);
            callWindow.setStatus("正在呼叫…");
            callWindow.setElapsed(0);
        }
    }

    /** 关闭语音通话窗口并停掉刷新定时器（幂等） */
    private void closeCallWindow() {
        if (callTicker != null) {
            callTicker.stop();
        }
        if (callWindow != null) {
            callWindow.close();
            callWindow = null;
        }
    }

    private String displayNameOf(String ip, String fallback) {
        if (fallback != null && !fallback.isEmpty()) {
            return fallback;
        }
        if (store != null && ip != null) {
            // 备注按设备(组)取:同组任何地址拿到同一个名字
            Store.Group g = store.groupOfIp(ip);
            if (g != null && g.displayName() != null && !g.displayName().isEmpty()) {
                return g.displayName();
            }
            for (Peer p : store.peers()) {
                if (ip.equals(p.ip)) {
                    return p.displayName();
                }
            }
        }
        return ip == null ? "" : ip;
    }

    /**
     * 来电弹窗(与Android端同构):深色面板+底部红色"拒绝"/绿色"接听"圆形电话图标按钮(语音、视频来电共用) */
    private void showIncomingDialog(String ip, String name, boolean video) {
        String shown = displayNameOf(ip, name);
        final JDialog dlg = new JDialog(frame, video ? "视频来电" : "来电", true);
        dlg.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        // 共享拒绝回调:标题栏X与"拒绝"按钮都走它(与旧windowClosing语义1:1)
        final Runnable reject = () -> {
            dlg.dispose();
            call.rejectIncoming();
        };
        // 兜底:Alt+F4/系统关闭仍走windowClosing(保留旧行为)
        dlg.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                reject.run();
            }
        });
        // 自绘chrome(必须在setVisible之前);X=拒绝
        WindowChrome.install(dlg, video ? "视频来电" : "来电", reject);
        dlg.add(buildIncomingPanel(shown, ip, video, reject,
                () -> {
                    dlg.dispose();
                    call.acceptIncoming();
                }), BorderLayout.CENTER);
        dlg.setSize(380, 280 + WindowChrome.DIALOG_TITLE_H);
        dlg.setLocationRelativeTo(frame);
        dlg.setVisible(true);
    }

    /**
     * 来电弹窗内容(类型+名称+IP+拒绝/接听按钮)。
     * 抽成独立静态方法:离屏探针(tools/ChromeProbe)可单独调用它,套上DialogChrome独立验证,不必启动整个ChatWindow */
    private static JComponent buildIncomingPanel(String shown, String ip, boolean video,
                                                 Runnable onReject, Runnable onAccept) {
        JPanel root = new JPanel(new BorderLayout(0, 0));
        root.setBackground(new Color(0x0E, 0x10, 0x13));
        root.setBorder(BorderFactory.createEmptyBorder(24, 24, 24, 24));

        JPanel mid = new JPanel(new GridLayout(0, 1, 0, 4));
        mid.setOpaque(false);
        JLabel kindLabel = new JLabel(video ? "视频来电（本机只接收画面）" : "语音来电", JLabel.CENTER);
        kindLabel.setForeground(new Color(0x8B, 0xD6, 0x9E));
        // 档位：常规 15（=发送文件按钮同档）
        kindLabel.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        // 大字号(22px):全局关AA下outline会锯齿⇒用AALabel局部显式开AA
        JLabel nameLabel = new Ui.AALabel(shown, JLabel.CENTER);
        nameLabel.setForeground(Color.WHITE);
        nameLabel.setFont(new Font(UI_FONT, Font.PLAIN, 22));
        JLabel ipLabel = new JLabel("IP：" + ip, JLabel.CENTER);
        ipLabel.setForeground(new Color(140, 146, 154));
        // 档位：常规 15（=发送文件按钮同档）
        ipLabel.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
        mid.add(kindLabel);
        mid.add(nameLabel);
        mid.add(ipLabel);
        root.add(mid, BorderLayout.CENTER);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.CENTER, 72, 0));
        btns.setOpaque(false);
        JButton reject = CallIcons.circleButton(CallIcons.hangup(28),
                new Color(0xD3, 0x2F, 0x2F), "拒绝", 64);
        reject.addActionListener(e -> onReject.run());
        JButton accept = CallIcons.circleButton(CallIcons.answer(28),
                new Color(0x2E, 0x7D, 0x32), "接听", 64);
        accept.addActionListener(e -> onAccept.run());
        btns.add(reject);
        btns.add(accept);
        root.add(btns, BorderLayout.SOUTH);

        return root;
    }

    public void hideWindow() {
        frame.setVisible(false);
    }

    public boolean isVisible() {
        return frame.isVisible();
    }

    /** 设置对话框：接收文件的保存位置（设备管理在主界面左侧列表里） */
    static final class SettingsDialog {
        static void show(final JFrame owner, final Store store, final Link link) {
            final JDialog d = new JDialog(owner, "设置", true);
            // 共享回调:标题栏X与"关闭"按钮都走它(X不syncNow就是行为回退)
            final Runnable close = () -> {
                d.dispose();
                link.syncNow();
            };
            // 自绘chrome(必须在setVisible之前);内容加到返回的chrome上
            WindowChrome.install(d, "设置", close);
            d.add(buildContent(d, store, link), BorderLayout.CENTER);

            JButton ok = Ui.primary(new JButton("关闭"));
            ok.addActionListener(e -> close.run());
            JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 6));
            // 深色主题下默认 JPanel 底色是 LAF 的浅灰：不显式染成 SURFACE 的话，
            // 弹窗就成了「只有外框是黑的、内容整片发白」（用户报的截图就是这个）。
            south.setOpaque(true);
            south.setBackground(Ui.SURFACE);
            south.add(ok);
            d.add(south, BorderLayout.SOUTH);

            // 高按内容首选(contentPane=DialogChrome的首选高已含32px标题栏):
            // 说明文字提到FS_MIN档后占的行更高,写死420会裁掉最后一段。
            int need = d.getContentPane().getPreferredSize().height + 8;
            d.setSize(470, Math.max(420 + WindowChrome.DIALOG_TITLE_H, need));
            d.setLocationRelativeTo(owner);
            d.setVisible(true);
        }

        /**
         * 设置窗口内容(保存位置+剪贴板)。
         * 抽成独立静态方法:离屏探针(tools/ChromeProbe)可单独调用它,套上DialogChrome独立验证,不必启动整个ChatWindow */
        static JComponent buildContent(JDialog owner, Store store, Link link) {
            JPanel dirBox = new JPanel();
            dirBox.setLayout(new BoxLayout(dirBox, BoxLayout.Y_AXIS));
            dirBox.setBorder(BorderFactory.createEmptyBorder(8, 8, 4, 8));
            // 透明底：底色由最外层 box 统一画（深色主题下不能留 LAF 的浅灰底）
            dirBox.setOpaque(false);

            JLabel t1 = new JLabel("收到文件的保存位置");
            // 档位：常规 15（=发送文件按钮同档）；标题与说明的层级由颜色区分（不用假粗）
            t1.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            t1.setForeground(Ui.TEXT_MAIN);
            t1.setAlignmentX(Component.LEFT_ALIGNMENT);
            dirBox.add(t1);

            final JLabel dirLabel = new JLabel(store.receivedDirText());
            // 档位：常规 15（=发送文件按钮同档）
            dirLabel.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            dirLabel.setForeground(Ui.TEXT_SUB);
            dirLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
            dirBox.add(dirLabel);

            JPanel dirBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            dirBtns.setOpaque(false);
            dirBtns.setAlignmentX(Component.LEFT_ALIGNMENT);

            JButton change = Ui.secondary(new JButton("更改…"));
            change.addActionListener(e -> {
                JFileChooser fc = new JFileChooser();
                fc.setDialogTitle("选择接收文件的保存位置");
                fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
                fc.setAcceptAllFileFilterUsed(false);
                File cur = new File(store.receivedDirText());
                if (cur.isDirectory()) {
                    fc.setCurrentDirectory(cur);
                }
                if (fc.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION
                        && fc.getSelectedFile() != null) {
                    store.setSaveDir(fc.getSelectedFile().getAbsolutePath());
                    dirLabel.setText(store.receivedDirText());
                    Log.i("接收目录已改为: " + store.receivedDirText());
                }
            });
            dirBtns.add(change);

            JButton reset = Ui.secondary(new JButton("恢复默认"));
            reset.addActionListener(e -> {
                store.setSaveDir("");
                dirLabel.setText(store.receivedDirText());
                Log.i("接收目录已恢复默认: " + store.receivedDirText());
            });
            dirBtns.add(reset);

            JButton open = Ui.secondary(new JButton("打开目录"));
            open.addActionListener(e -> {
                try {
                    File f = new File(store.receivedDirText());
                    if (!f.isDirectory()) {
                        f.mkdirs();
                    }
                    java.awt.Desktop.getDesktop().open(f);
                } catch (Throwable t) {
                    JOptionPane.showMessageDialog(owner,
                            "打开目录失败：" + t + "\n路径：" + store.receivedDirText());
                }
            });
            dirBtns.add(open);
            dirBox.add(dirBtns);

            JLabel hint = new JLabel("目录不可写时会自动回落到默认目录；同名文件自动加 (1)(2) 不覆盖。");
            // 档位：常规 15（=发送文件按钮同档）
            hint.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            hint.setForeground(Ui.TEXT_SUB);
            hint.setAlignmentX(Component.LEFT_ALIGNMENT);
            dirBox.add(hint);

            // 说明文字:宋体11px下笔画并成墨块且字形变形,字号用工程档位FS_MIN,颜色用TEXT_SUB跟主题。
            JLabel devHint = new JLabel("<html><body style='width:400px'>"
                    + "设备管理在左侧列表（常驻展开）：单击某项即连接、切为当前对话，右键可改备注/IP 或删除。"
                    + "聊天界面右上角的「清空」= 清空当前对话设备的记录。</body></html>");
            devHint.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
            devHint.setForeground(Ui.TEXT_SUB);
            devHint.setAlignmentX(Component.LEFT_ALIGNMENT);
            devHint.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
            dirBox.add(devHint);

            // ===== 剪贴板 =====
            // 本机复制内容本来就会自动推给手机,这两个按钮只是手动补偿;与安卓端设置页同构。
            JPanel clipBox = new JPanel();
            clipBox.setLayout(new BoxLayout(clipBox, BoxLayout.Y_AXIS));
            clipBox.setBorder(BorderFactory.createEmptyBorder(10, 8, 4, 8));
            clipBox.setOpaque(false);

            JLabel t2 = new JLabel("剪贴板");
            // 档位：常规 15（=发送文件按钮同档）
            t2.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            t2.setForeground(Ui.TEXT_MAIN);
            t2.setAlignmentX(Component.LEFT_ALIGNMENT);
            clipBox.add(t2);

            JPanel clipBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            clipBtns.setOpaque(false);
            clipBtns.setAlignmentX(Component.LEFT_ALIGNMENT);

            JButton pullBtn = Ui.secondary(new JButton("拉取手机剪贴板"));
            pullBtn.addActionListener(e -> link.pullPeerClip());
            clipBtns.add(pullBtn);

            JButton pushBtn = Ui.secondary(new JButton("推送剪贴板到手机"));
            pushBtn.addActionListener(e -> {
                String b = link.clipBuffer();
                if (b == null || b.isEmpty()) {
                    JOptionPane.showMessageDialog(owner, "本机剪贴板缓冲为空，先在电脑上复制点文本。",
                            "剪贴板", JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                link.sendClip(b, Clip.sha1(b));
            });
            clipBtns.add(pushBtn);
            clipBox.add(clipBtns);

            // 同devHint:去掉CSS里的font-size:11px与写死的color:#666(深色主题下灰字贴黑底几乎看不见),字号走FS_MIN档、颜色走TEXT_SUB;<b>假粗一并去掉
            JLabel clipHint = new JLabel("<html><body style='width:400px'>"
                    + "本机复制的内容会自动推给手机，平时不用点这两个按钮。"
                    + "手机端受系统限制，只在切回前台时读一次自己的剪贴板，所以「拉取」要等它在手机上操作过才有内容。"
                    + "</body></html>");
            clipHint.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
            clipHint.setForeground(Ui.TEXT_SUB);
            clipHint.setAlignmentX(Component.LEFT_ALIGNMENT);
            clipBox.add(clipHint);

            // ===== 开机自启 =====
            JPanel bootBox = new JPanel();
            bootBox.setLayout(new BoxLayout(bootBox, BoxLayout.Y_AXIS));
            bootBox.setBorder(BorderFactory.createEmptyBorder(10, 8, 4, 8));
            bootBox.setOpaque(false);

            JLabel t3 = new JLabel("开机自启");
            // 档位：常规 15（=发送文件按钮同档）
            t3.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            t3.setForeground(Ui.TEXT_MAIN);
            t3.setAlignmentX(Component.LEFT_ALIGNMENT);
            bootBox.add(t3);

            final JLabel bootState = new JLabel(" ");
            // 档位：常规 15（=发送文件按钮同档）
            bootState.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            bootState.setForeground(Ui.TEXT_SUB);
            bootState.setAlignmentX(Component.LEFT_ALIGNMENT);
            bootBox.add(bootState);

            JPanel bootBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            bootBtns.setOpaque(false);
            bootBtns.setAlignmentX(Component.LEFT_ALIGNMENT);

            final JButton bootBtn = Ui.secondary(new JButton("开启自启"));
            bootBtns.add(bootBtn);
            bootBox.add(bootBtns);

            final java.util.concurrent.atomic.AtomicBoolean bootOn =
                    new java.util.concurrent.atomic.AtomicBoolean(false);

            // 状态文案与按钮文案同源(都只看bootOn),避免两处各写一遍走岔
            final Runnable render = () -> {
                bootState.setText(bootOn.get()
                        ? "已开启：开机后自动启动，直接进托盘、不弹界面"
                        : "已关闭");
                bootBtn.setText(bootOn.get() ? "关闭自启" : "开启自启");
            };

            if (!Autostart.supported()) {
                bootState.setText("当前系统不支持开机自启（仅 Windows）");
                bootBtn.setVisible(false);
            } else {
                // 读注册表要起一个powershell进程(0.2~0.5s)⇒后台读,别拖慢设置页出现
                bootState.setText("正在读取当前状态…");
                bootBtn.setEnabled(false);
                Thread reader = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final String cur = Autostart.registeredCommand();
                        SwingUtilities.invokeLater(() -> {
                            bootOn.set(cur != null);
                            render.run();
                            bootBtn.setEnabled(true);
                        });
                    }
                }, "pp-autostart-read");
                reader.setDaemon(true);
                reader.start();

                bootBtn.addActionListener(e -> {
                    final boolean want = !bootOn.get();
                    bootBtn.setEnabled(false);
                    bootState.setText(want ? "正在注册开机自启…" : "正在取消开机自启…");
                    Thread worker = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            if (want) {
                                Autostart.enable();
                            } else {
                                Autostart.disable();
                            }
                            // 以注册表里的实际结果为准：组策略/精简系统可能拦住 HKCU 写入
                            final boolean now = Autostart.registeredCommand() != null;
                            SwingUtilities.invokeLater(() -> {
                                bootOn.set(now);
                                render.run();
                                if (now != want) {
                                    bootState.setText(want
                                            ? "注册未生效，详见 logs/pc.log"
                                            : "取消未生效，详见 logs/pc.log");
                                }
                                bootBtn.setEnabled(true);
                            });
                        }
                    }, "pp-autostart");
                    worker.setDaemon(true);
                    worker.start();
                });
            }

            JLabel bootHint = new JLabel("<html><body style='width:340px'>"
                    + "开启后每次登录 Windows 会在后台自动启动，只出现托盘图标、不弹出聊天窗口。"
                    + "注册项写在当前用户的启动项里（任务管理器 →「启动应用」可查看和管理），不需要管理员权限。"
                    + "</body></html>");
            bootHint.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
            bootHint.setForeground(Ui.TEXT_SUB);
            bootHint.setAlignmentX(Component.LEFT_ALIGNMENT);
            bootBox.add(bootHint);

            // ===== 视频接收画质上限 =====
            JPanel videoBox = new JPanel();
            videoBox.setLayout(new BoxLayout(videoBox, BoxLayout.Y_AXIS));
            videoBox.setBorder(BorderFactory.createEmptyBorder(10, 8, 4, 8));
            videoBox.setOpaque(false);

            JLabel t4 = new JLabel("视频接收画质上限");
            // 档位：常规 15（=发送文件按钮同档）
            t4.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            t4.setForeground(Ui.TEXT_MAIN);
            t4.setAlignmentX(Component.LEFT_ALIGNMENT);
            videoBox.add(t4);

            final JLabel videoState = new JLabel(" ");
            // 档位：常规 15（=发送文件按钮同档）
            videoState.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_STD));
            videoState.setForeground(Ui.TEXT_SUB);
            videoState.setAlignmentX(Component.LEFT_ALIGNMENT);
            videoBox.add(videoState);

            // 四档名与安卓`VideoLevel`表同序同字(下标即idx);分辨率/码率是表里的原值,不新设数字。
            // 做成四枚常驻钮而不是下拉:本仓库没有任何JComboBox先例,主题是自绘的,原生下拉在深色下是一块白底——与"控件常驻可见、单击直接切"的既有口径也不符。
            final String[] lvNames = {"流畅", "标清", "高清（推荐）", "超清"};
            final String[] lvDescs = {"480P/0.5M", "720P/1.5M", "1080P/2M", "1080P/5M"};
            JPanel videoBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
            videoBtns.setOpaque(false);
            videoBtns.setAlignmentX(Component.LEFT_ALIGNMENT);
            final JButton[] lvBtns = new JButton[lvNames.length];
            final Runnable renderVideo = () -> {
                int cur = store.videoMaxLevel();
                for (int i = 0; i < lvBtns.length; i++) {
                    if (i == cur) {
                        Ui.primary(lvBtns[i]);
                    } else {
                        Ui.secondary(lvBtns[i]);
                    }
                }
                videoState.setText("当前上限：" + lvNames[cur] + " " + lvDescs[cur]);
            };
            for (int i = 0; i < lvBtns.length; i++) {
                final int idx = i;
                lvBtns[i] = Ui.secondary(new JButton(lvNames[i]));
                lvBtns[i].addActionListener(e -> {
                    store.setVideoMaxLevel(idx);      // 内部 save()，立刻写回 config.json
                    renderVideo.run();
                    Log.i("视频接收上限已设为 L" + idx + "（" + lvNames[idx] + " " + lvDescs[idx] + "）");
                });
                videoBtns.add(lvBtns[i]);
            }
            renderVideo.run();   // 打开页面就上一次状态：高亮当前档 + 填「当前上限：…」
            videoBox.add(videoBtns);

            JLabel videoHint = new JLabel("<html><body style='width:340px'>"
                    + "本端能接收的最高档位：每次通话实际取「手机上选的」与这里的较小值，"
                    + "这里调低会把手机的高档夹下来。改完下一通生效，正在进行的通话不变；"
                    + "点一下就写入 config.json（老机器上文件里存的可能是旧值，打开这一页就能看到现状）。"
                    + "</body></html>");
            videoHint.setFont(new Font(UI_FONT, Font.PLAIN, Ui.FS_MIN));
            videoHint.setForeground(Ui.TEXT_SUB);
            videoHint.setAlignmentX(Component.LEFT_ALIGNMENT);
            videoBox.add(videoHint);

            JPanel box = new JPanel();
            box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
            box.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
            // 整个设置页的底色统一画在这里（DialogChrome 的圆角 SURFACE 之外再兜一层，
            // 否则四个分组各自是 LAF 默认的浅灰底 —— 深色主题下就是「只有外框黑、内容全白」）
            box.setOpaque(true);
            box.setBackground(Ui.SURFACE);
            box.add(dirBox);
            box.add(clipBox);
            box.add(bootBox);
            box.add(videoBox);
            return box;
        }
    }
}

