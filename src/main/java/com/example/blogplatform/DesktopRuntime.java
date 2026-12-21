package com.example.blogplatform;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import javax.swing.*;
import org.springframework.context.ConfigurableApplicationContext;

/** Desktop bundle: private local service, browser launch, tray controls and no console setup. */
final class DesktopRuntime {
    private static FileChannel channel;
    private static FileLock lock;
    private static Path home;
    private DesktopRuntime() {}
    static void configure() {
        System.setProperty("java.awt.headless", "false");
        try {
            String os=System.getProperty("os.name").toLowerCase();
            home=Path.of(System.getProperty("user.home"),os.contains("mac")?"Library/Application Support/Blog Platform":".blog-platform");
            Files.createDirectories(home);
            channel=FileChannel.open(home.resolve("desktop.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            lock=channel.tryLock();
            if(lock==null) { open(Files.readString(home.resolve("desktop-url.txt")).strip()); System.exit(0); }
            int port=8081;
            for(;port<8101;port++) { try(var socket=new ServerSocket()) { socket.bind(new InetSocketAddress("127.0.0.1",port)); break; } catch(java.io.IOException busy) {} }
            if(port==8101) throw new java.io.IOException("8081–8100 端口均被占用");
            System.setProperty("platform.home",home.toString());
            System.setProperty("platform.data-dir",home.resolve("data").toString());
            System.setProperty("server.address","127.0.0.1");
            System.setProperty("server.port",Integer.toString(port));
            System.setProperty("logging.file.name",home.resolve("desktop.log").toString());
            System.setProperty("spring.main.headless","false");
            Files.writeString(home.resolve("desktop-url.txt"),"http://127.0.0.1:"+port+"/admin/");
        } catch(Exception e) {
            JOptionPane.showMessageDialog(null,"无法打开博客发布台："+e.getMessage(),"博客发布台",JOptionPane.ERROR_MESSAGE);
            System.exit(1);
        }
    }
    static void ready(ConfigurableApplicationContext context) {
        EventQueue.invokeLater(()-> {
            try {
                String url=Files.readString(home.resolve("desktop-url.txt")).strip();
                open(url);
                if(SystemTray.isSupported()) {
                    BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
                    Graphics2D g=image.createGraphics();g.setColor(new Color(45,92,67));g.fillRoundRect(0,0,32,32,10,10);g.setColor(Color.WHITE);g.setFont(new Font(Font.SANS_SERIF,Font.BOLD,22));g.drawString("B",8,24);g.dispose();
                    PopupMenu menu=new PopupMenu();MenuItem launch=new MenuItem("打开管理台");launch.addActionListener(event->{try{open(url);}catch(Exception ignored){}});menu.add(launch);
                    MenuItem quit=new MenuItem("退出发布台");quit.addActionListener(event->{context.close();System.exit(0);});menu.add(quit);
                    TrayIcon tray=new TrayIcon(image,"博客发布台",menu);tray.setImageAutoSize(true);SystemTray.getSystemTray().add(tray);
                }
            } catch(Exception e) { JOptionPane.showMessageDialog(null,"服务已启动，请在浏览器打开 http://127.0.0.1:"+System.getProperty("server.port")+"/admin/","博客发布台",JOptionPane.INFORMATION_MESSAGE); }
        });
    }
    private static void open(String url) throws Exception {
        if(System.getProperty("os.name").toLowerCase().contains("mac")) new ProcessBuilder("/usr/bin/open",url).start();
        else Desktop.getDesktop().browse(URI.create(url));
    }
}
