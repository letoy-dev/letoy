import java.awt.*;
import java.awt.geom.*;
import java.awt.image.*;
import java.io.*;
import javax.imageio.*;

/**
 * letoy 启动图标位图生成器（传统 mipmap 用；自适应图标走 drawable 矢量）。
 * 字形=粗线半圆眼版（画布 1024，2026-11-24 定稿）：
 *   L 竖+中线脚（脚右端 364、转角 y=480；0.49.185 收横脚、0.49.188 整笔上移）、T 横（左端 340）+鼻竖（缩到 578）、
 *   左眼=上半圆环（圆心 384,384 中线 R52，两头圆头）+ o 整环（圆心 640,384 R52）、
 *   y 右竖（顶 340，缩到 432）+ 笑嘴真圆弧 R256 圆心(512,432) 0°→135°（圆心上提 dy=80）。
 * 线宽 56 全圆头，墨 #16283C 金 #FCCD39；与 res/drawable/ic_launcher_foreground.xml 保持同步。
 * 注意本机 Arc2D 正角度=屏幕逆时针（向上扫），笑嘴用负 extent；左眼半环用 arcPath 折线，不依赖这个方向。
 * 跑法：javac LetoyIconGen.java && java LetoyIconGen <res 目录>
 */
public class LetoyIconGen {
    static final float W = 56f;
    static final Color BG = new Color(0xFC, 0xCD, 0x39);
    static final Color INK = new Color(0x16, 0x28, 0x3C);
    static final double DY = 80, T_END = 578, EXT = 135;

    public static void main(String[] args) throws Exception {
        File res = new File(args[0]);
        int[][] dpis = { { 48, 0 }, { 72, 1 }, { 96, 2 }, { 144, 3 }, { 192, 4 } };
        String[] dirs = { "mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi" };
        for (int[] d : dpis) {
            File out = new File(res, dirs[d[1]]);
            out.mkdirs();
            ImageIO.write(render(d[0], 0), "png", new File(out, "ic_launcher.png"));
            ImageIO.write(render(d[0], 1), "png", new File(out, "ic_launcher_round.png"));
            System.out.println(dirs[d[1]] + " " + d[0] + "px ok");
        }
    }

    /** 圆弧折线：角度屏幕顺时针为正、0°=右（屏幕坐标 y 向下），a0→a1 */
    static Path2D arcPath(double cx, double cy, double r, double a0, double a1) {
        Path2D p = new Path2D.Double();
        int n = Math.max(8, (int) Math.ceil(Math.abs(a1 - a0)));
        for (int i = 0; i <= n; i++) {
            double th = Math.toRadians(a0 + (a1 - a0) * i / n);
            double x = cx + r * Math.cos(th), y = cy + r * Math.sin(th);
            if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
        }
        return p;
    }

    /** mask: 0=圆角方（200/1024 半径） 1=圆 */
    static BufferedImage render(int size, int mask) {
        int ss = size * 4; // 4x 超采样
        BufferedImage img = new BufferedImage(ss, ss, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        double s = ss / 1024.0;
        g.scale(s, s);
        g.setColor(BG);
        if (mask == 0) g.fill(new RoundRectangle2D.Double(0, 0, 1024, 1024, 200, 200));
        else g.fill(new Ellipse2D.Double(0, 0, 1024, 1024));
        g.setColor(INK);
        g.setStroke(new BasicStroke(W, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));

        g.translate(0, DY / 2.0); // 圆心上提后整体下移一半，字形垂直居中（与定稿对比图一致）

        g.draw(new Line2D.Double(340, 256, 768, 256));              // T 横（左端右移，与 L 顶缝 28）
        g.draw(new Line2D.Double(512, 256, 512, T_END));            // T 竖（随圆心上提缩短）
        Path2D ell = new Path2D.Double();                           // L（圆角 join 处理转角）
        ell.moveTo(256, 256); ell.lineTo(256, 480); ell.lineTo(364, 480);
        g.draw(ell);

        double r = 52;                                              // 左眼：上半圆环，两头圆头
        g.draw(arcPath(384, 384, r, 180, 360));                      // 左端起过顶到右端

        g.draw(new Ellipse2D.Double(640 - r, 384 - r, r * 2, r * 2)); // o 右眼：整环

        double ac = 512 - DY;                                       // y 右竖 + 笑嘴弧
        g.draw(new Line2D.Double(768, 340, 768, ac));               // y 竖顶下移，与 T 横缝 28
        g.draw(new Arc2D.Double(512 - 256, ac - 256, 512, 512, 0, -EXT, Arc2D.OPEN));
        g.dispose();

        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D d = out.createGraphics();
        d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        d.drawImage(img.getScaledInstance(size, size, Image.SCALE_AREA_AVERAGING), 0, 0, null);
        d.dispose();
        return out;
    }
}
