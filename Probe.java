import java.util.concurrent.TimeUnit;

public class Probe {
  static String start(ProcessHandle h) {
    return h.info().startInstant().map(Object::toString).orElse("none");
  }
  static boolean child(ProcessHandle h) {
    return ProcessHandle.current().children().anyMatch(h::equals);
  }
  public static void main(String[] a) throws Exception {
    for (int settle : new int[] {0, 200}) {
      int n = 60, startChanged = 0, unequal = 0, unequalLater = 0,
          notChild = 0, notChildLater = 0, ofStartBad = 0, survived = 0,
          survivedWithEarlyMismatch = 0, dead = 0, printed = 0;
      long drift = 0;
      for (int i = 0; i < n; i++) {
        long wall = System.currentTimeMillis(), mono = System.nanoTime();
        Process p = new ProcessBuilder("sleep", "60").start();
        ProcessHandle h = p.toHandle();
        ProcessHandle of = ProcessHandle.of(p.pid()).orElse(null);
        String s0 = start(h);
        boolean eq0 = h.equals(of), ch0 = child(h);
        if (settle > 0) Thread.sleep(settle);
        String s1 = start(h);
        ProcessHandle of1 = ProcessHandle.of(p.pid()).orElse(null);
        boolean eq1 = h.equals(of1), ch1 = child(h);
        if (!h.isAlive()) dead++;
        if (!s0.equals(s1)) startChanged++;
        if (!eq0) unequal++;
        if (!eq1) unequalLater++;
        if (!ch0) notChild++;
        if (!ch1) notChildLater++;
        p.destroyForcibly();
        if (!p.waitFor(1, TimeUnit.SECONDS)) {
          survived++;
          if (!eq1) survivedWithEarlyMismatch++;
          if (printed++ < 5)
            System.out.println("  survivor start " + s0 + " -> " + s1
                + " equal " + eq0 + "/" + eq1 + " child " + ch0 + "/" + ch1
                + " alive " + p.isAlive() + "/" + h.isAlive());
          new ProcessBuilder("/bin/kill", "-9", "" + p.pid()).start().waitFor();
          System.out.println("  after kill -9: "
              + p.waitFor(2, TimeUnit.SECONDS));
        }
        drift = Math.max(drift, Math.abs((System.currentTimeMillis() - wall)
            - (System.nanoTime() - mono) / 1000000));
      }
      System.out.println("JVM settle " + settle + " ms: " + n + " children, "
          + startChanged + " start changed, " + unequal + "/" + unequalLater
          + " unequal to of(pid) early/late, " + notChild + "/" + notChildLater
          + " missing in children() early/late, " + dead + " handle not alive, "
          + survived + " survived destroyForcibly (" + survivedWithEarlyMismatch
          + " unequal), clock drift " + drift + " ms");
    }
  }
}
