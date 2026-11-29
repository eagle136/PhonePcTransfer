package com.phonepctransfer.pc;

import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.TransferHandler;
import javax.swing.undo.CannotRedoException;
import javax.swing.undo.CannotUndoException;
import javax.swing.undo.UndoManager;

/**
 * 底部消息输入框的**右键菜单**：撤销 / 重做 / 剪切 / 复制 / 粘贴 / 删除 / 全选。
 *
 * <p>为什么不用 JTextField 自带的 popup：Swing 文本组件的右键菜单由 LAF（BasicTextUI）
 * 决定装不装、装哪些项，本应用没设系统 LAF（走 Metal），实测右键没有菜单、只能用快捷键。
 * 这里改成**自己装一份、自己接管鼠标事件**，行为与外观都不再随 LAF 变：
 * <ul>
 *   <li>菜单项一律走 {@code JTextField.cut()/copy()/paste()} —— 它们内部仍走
 *       {@link TransferHandler}，所以 {@link FileDrop} 包在输入框上的「粘贴文件 = 直接发送」
 *       逻辑保持有效，不会因为我们加了菜单就退化成插路径文本；</li>
 *   <li>启用状态在**每次弹出时现算**（选区 / 剪贴板 / 撤销栈），不会出现「没有选区却可点复制」；</li>
 *   <li>右键点在选区**之外**才移动光标（点在选区里保留选区，方便直接「复制」）；
 *       点在没有选区的地方则把光标落过去，粘贴就插在鼠标位置；</li>
 *   <li>菜单每次现建，配色过 {@link Ui#theme}，主题切换后下一次右键即新配色，
 *       不需要额外注册主题监听（JPopupMenu 不在组件树里，长存菜单反而要自己维护）；</li>
 *   <li>顺带补上 Swing 默认没有的 **Ctrl+Z 撤销 / Ctrl+Y（或 Ctrl+Shift+Z）重做**，
 *       发送后清空撤销栈，避免撤销把刚发出去的文本又捞回输入框。</li>
 * </ul>
 */
final class InputMenu {

    /** 撤销管理器挂在输入框上的 client property 键：发送后要清栈，得能取回来 */
    private static final String UNDO_PROP = "pp.undoManager";

    private InputMenu() {
    }

    /** 给消息输入框装右键菜单（在 Ui.field 之后调用一次即可） */
    static void install(JTextField field) {
        UndoManager undo = new UndoManager();
        undo.setLimit(200);
        field.getDocument().addUndoableEditListener(undo);
        field.putClientProperty(UNDO_PROP, undo);

        bindUndoRedo(field, undo);

        // 右键：按下/松开都判一次 popup 触发（Windows 在松开、部分平台在按下），只认其中一次并消费掉
        MouseAdapter popup = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                maybePopup(field, e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybePopup(field, e);
            }
        };
        field.addMouseListener(popup);

        // 键盘唤起（菜单键 / Shift+F10）：没有鼠标位置，就在光标处弹出，快捷键之外也有一条不用记键位的路
        installKeyTrigger(field, KeyStroke.getKeyStroke(KeyEvent.VK_CONTEXT_MENU, 0));
        installKeyTrigger(field, KeyStroke.getKeyStroke(KeyEvent.VK_F10, InputEvent.SHIFT_DOWN_MASK));
    }

    /** 发送后清空撤销栈：否则 Ctrl+Z 能把刚清掉的已发文本撤回来 */
    static void resetUndo(JTextField field) {
        Object o = field.getClientProperty(UNDO_PROP);
        if (o instanceof UndoManager) {
            ((UndoManager) o).discardAllEdits();
        }
    }

    // ==================== 弹出 ====================

    private static void maybePopup(JTextField field, MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        caretToPoint(field, e);
        field.requestFocusInWindow();
        showMenu(field, e.getX(), e.getY());
        // 消费掉：避免个别 LAF 同时再弹一个自己的菜单
        e.consume();
    }

    /**
     * 右键落点与光标：点在选区之外才移动光标（点在选区内保留选区，方便「复制」）。
     * 无选区的普通输入框，这条等价于「光标跟着鼠标走」，粘贴就插在点的位置。
     */
    private static void caretToPoint(JTextField field, MouseEvent e) {
        int off = field.viewToModel2D(e.getPoint());
        if (off < 0) {
            return;
        }
        int selStart = field.getSelectionStart();
        int selEnd = field.getSelectionEnd();
        boolean insideSelection = selStart != selEnd && off >= selStart && off <= selEnd;
        if (!insideSelection) {
            field.setCaretPosition(off);
        }
    }

    private static void showMenu(JTextField field, int x, int y) {
        JPopupMenu pm = build(field);
        Ui.theme(pm);
        pm.show(field, Math.max(0, x), Math.max(0, y));
    }

    /** 菜单键 / Shift+F10：在光标处弹出（光标在行尾时贴到行尾矩形右侧，避免菜单盖住字） */
    private static void showMenuAtCaret(JTextField field) {
        int x = 0;
        int y = 0;
        try {
            Rectangle2D r = field.modelToView2D(field.getCaretPosition());
            if (r != null) {
                x = (int) r.getX();
                y = (int) (r.getY() + r.getHeight());
            }
        } catch (Exception ignore) {
            // modelToView2D 抛 BadLocationException（光标越界）/ 组件尚未布局时退回左上角，不影响菜单本身可用
        }
        field.requestFocusInWindow();
        showMenu(field, x, y);
    }

    private static void installKeyTrigger(JTextField field, KeyStroke ks) {
        String key = "pp.inputMenu." + ks;
        field.getInputMap(JComponent.WHEN_FOCUSED).put(ks, key);
        field.getActionMap().put(key, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                showMenuAtCaret(field);
            }
        });
    }

    // ==================== 菜单内容 ====================

    private static JPopupMenu build(JTextField field) {
        JPopupMenu pm = new JPopupMenu();
        UndoManager undo = undoOf(field);

        boolean hasSel = field.getSelectionStart() != field.getSelectionEnd();
        boolean editable = field.isEditable();
        boolean hasText = field.getDocument().getLength() > 0;

        item(pm, "撤销", KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK,
                undo != null && undo.canUndo(), () -> undoOnce(undo, true));
        item(pm, "重做", KeyEvent.VK_Y, InputEvent.CTRL_DOWN_MASK,
                undo != null && undo.canRedo(), () -> undoOnce(undo, false));
        pm.addSeparator();

        item(pm, "剪切", KeyEvent.VK_X, InputEvent.CTRL_DOWN_MASK,
                editable && hasSel, field::cut);
        item(pm, "复制", KeyEvent.VK_C, InputEvent.CTRL_DOWN_MASK,
                hasSel, field::copy);
        // 粘贴是否可用看 TransferHandler：FileDrop 包过一层后，剪贴板里是文件时同样算「可粘贴」
        item(pm, "粘贴", KeyEvent.VK_V, InputEvent.CTRL_DOWN_MASK,
                editable && canPaste(field), field::paste);
        item(pm, "删除", KeyEvent.VK_DELETE, 0,
                editable && hasSel, () -> field.replaceSelection(""));
        pm.addSeparator();
        item(pm, "全选", KeyEvent.VK_A, InputEvent.CTRL_DOWN_MASK,
                hasText, field::selectAll);
        return pm;
    }

    private static void item(JPopupMenu pm, String text, int keyCode, int mods,
                             boolean enabled, Runnable action) {
        JMenuItem mi = new JMenuItem(text);
        // 档位：常规 15（与顶栏「地址▼」菜单同档；未显式设时吃 PopupMenu.font，这里显式钉死防 LAF 差异）
        mi.setFont(new Font(Ui.FONT, Font.PLAIN, Ui.FS_STD));
        if (keyCode != 0) {
            mi.setAccelerator(KeyStroke.getKeyStroke(keyCode, mods));
        }
        mi.setEnabled(enabled);
        mi.addActionListener(e -> action.run());
        pm.add(mi);
    }

    /** 剪贴板里有没有本输入框能吃的东西（文本 / 文件列表都算，见 FileDrop） */
    private static boolean canPaste(JTextField field) {
        TransferHandler th = field.getTransferHandler();
        if (th == null) {
            return false;
        }
        try {
            Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
            return th.canImport(field, cb.getAvailableDataFlavors());
        } catch (RuntimeException ex) {
            // 剪贴板被别的进程占用 / 无系统剪贴板（RDP 边缘情况）：当作不可粘贴，菜单项置灰即可
            return false;
        }
    }

    // ==================== 撤销 / 重做 ====================

    private static UndoManager undoOf(JTextField field) {
        Object o = field.getClientProperty(UNDO_PROP);
        return o instanceof UndoManager ? (UndoManager) o : null;
    }

    private static void undoOnce(UndoManager undo, boolean isUndo) {
        if (undo == null) {
            return;
        }
        try {
            if (isUndo) {
                if (undo.canUndo()) {
                    undo.undo();
                }
            } else if (undo.canRedo()) {
                undo.redo();
            }
        } catch (CannotUndoException | CannotRedoException ignore) {
            // 栈被清空（发送后 discardAllEdits）与 canUndo 之间理论上没有并发，这里只做兜底
        }
    }

    /** Ctrl+Z 撤销、Ctrl+Y / Ctrl+Shift+Z 重做（Swing 默认没有这组绑定） */
    private static void bindUndoRedo(JTextField field, UndoManager undo) {
        bind(field, KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK),
                () -> undoOnce(undo, true));
        bind(field, KeyStroke.getKeyStroke(KeyEvent.VK_Y, InputEvent.CTRL_DOWN_MASK),
                () -> undoOnce(undo, false));
        bind(field, KeyStroke.getKeyStroke(KeyEvent.VK_Z,
                        InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK),
                () -> undoOnce(undo, false));
    }

    private static void bind(JTextField field, KeyStroke ks, Runnable action) {
        String key = "pp.undo." + ks;
        field.getInputMap(JComponent.WHEN_FOCUSED).put(ks, key);
        field.getActionMap().put(key, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }
}
