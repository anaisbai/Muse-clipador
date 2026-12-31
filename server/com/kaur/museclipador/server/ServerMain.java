package com.kaur.museclipador.server;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Servidor de ativação sem ROOT.
 *
 * Roda como usuário shell via:
 *   CLASSPATH=/data/local/tmp/muse-server.dex app_process /system/bin \
 *       com.kaur.museclipador.server.ServerMain
 *
 * O usuário shell tem permissão de injetar eventos de entrada, então este
 * processo consegue:
 *  - ler teclado/mouse físicos de /dev/input/event* (evdev) e mandar pro app;
 *  - receber comandos de toque do app e injetar MotionEvents multitouch
 *    reais de touchscreen (InputManager.injectInputEvent via reflexão).
 *
 * Protocolo (linhas de texto, localhost:27183):
 *   servidor -> app:  KEY <evdev> <0|1> | REL <dx> <dy> | BTN <evdev> <0|1> | SCROLL <n>
 *   app -> servidor:  D <id> <x> <y> | M <id> <x> <y> | U <id> <x> <y> | R (soltar todos)
 */
public final class ServerMain {
    private static final int PORT = 27183;

    // evdev: tipos e códigos
    private static final int EV_KEY = 0x01;
    private static final int EV_REL = 0x02;
    private static final int REL_X = 0x00;
    private static final int REL_Y = 0x01;
    private static final int REL_WHEEL = 0x08;
    private static final int REL_WHEEL_HI_RES = 0x0b;
    private static final int BTN_MOUSE = 0x110;

    private volatile BufferedWriter toApp;
    private final TouchInjector injector = new TouchInjector();

    public static void main(String[] args) throws Exception {
        new ServerMain().run();
    }

    private static volatile boolean started = false;

    /** Usado pela ativação via Shizuku (serviço do usuário). */
    public static void startInThread() {
        if (started) return;
        started = true;
        Thread t = new Thread(() -> {
            try {
                new ServerMain().run();
            } catch (Exception e) {
                started = false;
            }
        }, "muse-server");
        t.setDaemon(true);
        t.start();
    }

    private volatile Socket currentClient;

    private void run() throws Exception {
        startInputReaders();
        startHotplugWatcher();
        ServerSocket server = new ServerSocket(PORT);
        System.out.println("Muse Clipador server ouvindo em " + PORT);
        while (true) {
            Socket client = server.accept();
            client.setTcpNoDelay(true);
            // Cliente novo substitui o antigo: reconexão nunca trava.
            Socket old = currentClient;
            currentClient = client;
            if (old != null) {
                try { old.close(); } catch (Exception ignored) {}
            }
            Thread t = new Thread(() -> serveClient(client), "muse-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void serveClient(Socket client) {
        BufferedWriter writer = null;
        try {
            writer = new BufferedWriter(new OutputStreamWriter(client.getOutputStream()));
            toApp = writer;
            send("STATUS injector=" + injector.status()
                    + " dispositivos=" + openDevices.size()
                    + " evdev_ok=" + evdevOk + " evdev_falha=" + evdevFail + " grab=" + grabOk);
            BufferedReader fromApp = new BufferedReader(
                    new InputStreamReader(client.getInputStream()));
            String line;
            while ((line = fromApp.readLine()) != null) {
                handleCommand(line.trim());
            }
        } catch (Exception ignored) {
        } finally {
            if (toApp == writer) {
                toApp = null;
                injector.releaseAll();
            }
            try { client.close(); } catch (Exception ignored) {}
        }
    }

    static volatile int evdevOk = 0;
    static volatile int grabOk = 0;
    static volatile int evdevFail = 0;
    private final java.util.Set<String> openDevices =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Mouse/teclado conectado depois da ativação também é reconhecido. */
    private void startHotplugWatcher() {
        Thread t = new Thread(() -> {
            while (true) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                startInputReaders();
            }
        }, "muse-hotplug");
        t.setDaemon(true);
        t.start();
    }

    private void handleCommand(String line) {
        if (line.isEmpty()) return;
        String[] p = line.split(" ");
        try {
            switch (p[0]) {
                case "D":
                    injector.down(Integer.parseInt(p[1]),
                            Float.parseFloat(p[2]), Float.parseFloat(p[3]));
                    break;
                case "M":
                    injector.move(Integer.parseInt(p[1]),
                            Float.parseFloat(p[2]), Float.parseFloat(p[3]));
                    break;
                case "U":
                    injector.up(Integer.parseInt(p[1]));
                    break;
                case "R":
                    injector.releaseAll();
                    break;
            }
        } catch (Exception ignored) {
        }
    }

    private synchronized void send(String line) {
        BufferedWriter w = toApp;
        if (w == null) return;
        try {
            w.write(line);
            w.write('\n');
            w.flush();
        } catch (Exception ignored) {
        }
    }

    /** Uma thread por /dev/input/event*: teclado e mouse aparecem como dispositivos separados. */
    private void startInputReaders() {
        File dir = new File("/dev/input");
        File[] devices = dir.listFiles((d, name) -> name.startsWith("event"));
        if (devices == null) return;
        for (File device : devices) {
            if (!openDevices.add(device.getName())) continue;
            Thread t = new Thread(() -> {
                try {
                    readDevice(device);
                } finally {
                    openDevices.remove(device.getName());
                }
            }, "input-" + device.getName());
            t.setDaemon(true);
            t.start();
        }
    }

    private void readDevice(File device) {
        // struct input_event (64-bit): timeval(16) + type(2) + code(2) + value(4) = 24 bytes
        byte[] buffer = new byte[24];
        int pendingDx = 0;
        int pendingDy = 0;
        int hiResAccum = 0;
        boolean sawHiRes = false;
        try (FileInputStream in = new FileInputStream(device)) {
            evdevOk++;
            // EVIOCGRAB: segura o dispositivo só pro servidor. É isso que faz
            // a setinha do Android SUMIR e ficar só a do mapeador (igual Panda).
            try {
                java.io.FileDescriptor fd = in.getFD();
                Class<?> os = Class.forName("android.system.Os");
                java.lang.reflect.Method ioctlBytes = null;
                java.lang.reflect.Method ioctlInt = null;
                java.lang.reflect.Method ioctlObj = null;
                for (java.lang.reflect.Method m : os.getDeclaredMethods()) {
                    m.setAccessible(true);
                    if (!m.getName().equals("ioctl")) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 3 && pt[2] == byte[].class) ioctlBytes = m;
                    if (pt.length == 3 && pt[2] == int.class) ioctlInt = m;
                    if (pt.length == 3 && pt[2] == Object.class) ioctlObj = m;
                }
                byte[] relBits = new byte[8];
                if (ioctlBytes != null) ioctlBytes.invoke(null, fd, 0x80084522, relBits);
                boolean hasRel = (relBits[0] & 0x03) != 0;
                byte[] keyBits = new byte[96];
                if (ioctlBytes != null) ioctlBytes.invoke(null, fd, 0x80604521, keyBits);
                boolean hasKeys = (keyBits[30 / 8] & (1 << (30 % 8))) != 0
                        || (keyBits[272 / 8] & (1 << (272 % 8))) != 0;
                byte[] absBits = new byte[8];
                if (ioctlBytes != null) ioctlBytes.invoke(null, fd, 0x80084523, absBits);
                boolean hasAbs = (absBits[0] & 0x03) != 0;
                System.out.println("caps " + device.getName() + " rel=" + hasRel
                        + " keys=" + hasKeys + " abs=" + hasAbs
                        + " ioctlInt=" + (ioctlInt != null) + " ioctlObj=" + (ioctlObj != null));
                if ((hasRel || hasKeys) && !hasAbs) {
                    if (ioctlInt != null) ioctlInt.invoke(null, fd, 0x40044590, 1);
                    else if (ioctlObj != null) ioctlObj.invoke(null, fd, 0x40044590, Integer.valueOf(1));
                    else throw new Exception("sem Os.ioctl");
                    grabOk++;
                    System.out.println("grab " + device.getName() + " ok");
                }
            } catch (Exception e) {
                System.out.println("grab " + device.getName() + " falhou: " + e);
            }
            while (true) {
                int read = 0;
                while (read < buffer.length) {
                    int n = in.read(buffer, read, buffer.length - read);
                    if (n < 0) return;
                    read += n;
                }
                ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
                int type = bb.getShort(16) & 0xFFFF;
                int code = bb.getShort(18) & 0xFFFF;
                int value = bb.getInt(20);
                if (type == EV_REL) {
                    if (code == REL_X) pendingDx += value;
                    else if (code == REL_Y) pendingDy += value;
                    else if (code == REL_WHEEL_HI_RES && value != 0) {
                        sawHiRes = true;
                        hiResAccum += value;
                        while (hiResAccum >= 120) { send("SCROLL 1"); hiResAccum -= 120; }
                        while (hiResAccum <= -120) { send("SCROLL -1"); hiResAccum += 120; }
                    }
                    else if (code == REL_WHEEL && value != 0 && !sawHiRes) send("SCROLL " + value);
                } else if (type == 0) { // EV_SYN: fim do pacote — manda o delta acumulado junto
                    if (pendingDx != 0 || pendingDy != 0) {
                        send("REL " + pendingDx + " " + pendingDy);
                        pendingDx = 0;
                        pendingDy = 0;
                    }
                } else if (type == EV_KEY && value != 2) { // ignora auto-repeat
                    if (code >= BTN_MOUSE && code <= BTN_MOUSE + 8) {
                        send("BTN " + code + " " + (value == 0 ? 0 : 1));
                    } else {
                        send("KEY " + code + " " + (value == 0 ? 0 : 1));
                    }
                }
            }
        } catch (Exception e) {
            evdevFail++;
            System.out.println("evdev " + device.getName() + ": " + e);
        }
    }

    /**
     * Injeção multitouch via InputManager (API oculta, acessível ao shell).
     * Mantém o estado de todos os dedos e monta um MotionEvent completo a
     * cada mudança, com pointer ids estáveis — analógico, câmera e tiro
     * simultâneos sem um cancelar o outro.
     */
    static final class TouchInjector {
        private final Map<Integer, float[]> pointers = new HashMap<>();
        private float lastX = 0;
        private float lastY = 0;
        private long downTime = 0;
        private Object inputManager;
        private Method injectMethod;
        String path = "falhou";
        volatile boolean lastInjectOk = false;

        TouchInjector() {
            // Cadeia de fallbacks: InputManager -> InputManagerGlobal -> IInputManager
            String[][] candidates = {
                {"android.hardware.input.InputManager", "inputmanager"},
                {"android.hardware.input.InputManagerGlobal", "global"},
            };
            for (String[] c : candidates) {
                try {
                    Class<?> cls = Class.forName(c[0]);
                    Object inst = cls.getMethod("getInstance").invoke(null);
                    Method m = cls.getMethod("injectInputEvent",
                            android.view.InputEvent.class, int.class);
                    inputManager = inst;
                    injectMethod = m;
                    path = c[1];
                    return;
                } catch (Exception e) {
                    System.out.println(c[0] + " indisponível: " + e);
                }
            }
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Object binder = sm.getMethod("getService", String.class).invoke(null, "input");
                Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
                Object svc = stub.getMethod("asInterface", android.os.IBinder.class)
                        .invoke(null, binder);
                for (Method m : svc.getClass().getMethods()) {
                    if (m.getName().equals("injectInputEvent")
                            && m.getParameterTypes().length == 2) {
                        inputManager = svc;
                        injectMethod = m;
                        path = "iinputmanager";
                        return;
                    }
                }
            } catch (Exception e) {
                System.out.println("IInputManager indisponível: " + e);
            }
        }

        synchronized void down(int id, float x, float y) {
            lastX = x; lastY = y;
            boolean first = pointers.isEmpty();
            pointers.put(id, new float[]{x, y});
            if (first) downTime = android.os.SystemClock.uptimeMillis();
            dispatch(first
                    ? android.view.MotionEvent.ACTION_DOWN
                    : android.view.MotionEvent.ACTION_POINTER_DOWN, id);
        }

        synchronized void move(int id, float x, float y) {
            float[] p = pointers.get(id);
            if (p == null) {
                down(id, x, y);
                return;
            }
            p[0] = x;
            p[1] = y;
            dispatch(android.view.MotionEvent.ACTION_MOVE, id);
        }

        boolean ready() { return inputManager != null; }
        String status() { return path; }

        synchronized void up(int id) {
            if (!pointers.containsKey(id)) {
                // Toque rápido sem DOWN registrado: sintetiza down+up.
                down(id, lastX, lastY);
            }
            boolean last = pointers.size() == 1;
            dispatch(last
                    ? android.view.MotionEvent.ACTION_UP
                    : android.view.MotionEvent.ACTION_POINTER_UP, id);
            pointers.remove(id);
        }

        synchronized void releaseAll() {
            if (pointers.isEmpty()) return;
            dispatch(android.view.MotionEvent.ACTION_CANCEL, -1);
            pointers.clear();
        }

        private void dispatch(int action, int actionId) {
            if (inputManager == null || pointers.isEmpty()) return;
            int count = pointers.size();
            android.view.MotionEvent.PointerProperties[] props =
                    new android.view.MotionEvent.PointerProperties[count];
            android.view.MotionEvent.PointerCoords[] coords =
                    new android.view.MotionEvent.PointerCoords[count];
            int index = 0;
            int actionIndex = 0;
            for (Map.Entry<Integer, float[]> e : pointers.entrySet()) {
                props[index] = new android.view.MotionEvent.PointerProperties();
                props[index].id = e.getKey();
                props[index].toolType = android.view.MotionEvent.TOOL_TYPE_FINGER;
                coords[index] = new android.view.MotionEvent.PointerCoords();
                coords[index].x = e.getValue()[0];
                coords[index].y = e.getValue()[1];
                coords[index].pressure = 1f;
                coords[index].size = 1f;
                if (e.getKey() == actionId) actionIndex = index;
                index++;
            }
            int fullAction = action;
            if (action == android.view.MotionEvent.ACTION_POINTER_DOWN
                    || action == android.view.MotionEvent.ACTION_POINTER_UP) {
                fullAction = action | (actionIndex
                        << android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            }
            long now = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent event = android.view.MotionEvent.obtain(
                    downTime == 0 ? now : downTime, now, fullAction, count,
                    props, coords, 0, 0, 1f, 1f, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                // Sem displayId o Android pode descartar o toque injetado.
                try {
                    event.getClass().getMethod("setDisplayId", int.class).invoke(event, 0);
                } catch (Exception ignored) {}
                // 1 = WAIT_FOR_RESULT: sabemos se o toque foi aceito.
                Object result = injectMethod.invoke(inputManager, event, 1);
                lastInjectOk = !(result instanceof Boolean) || (Boolean) result;
            } catch (Exception e) {
                lastInjectOk = false;
                System.out.println("inject falhou: " + e);
            } finally {
                event.recycle();
            }
        }
    }
}
