package school.classboard.teacher;

// 在普通 JDK 下检查调速边界，无需模拟器或真实教室。
public final class PreviewPacerTest {
    private static void expect(long expected, long actual) {
        if (expected != actual) throw new AssertionError(expected + " != " + actual);
    }

    public static void main(String[] args) {
        PreviewPacer p = new PreviewPacer();
        expect(20, p.delay(true, true, false, false, false, 20));
        expect(5, p.delay(true, true, false, false, false, 80));
        expect(83, p.delay(true, false, false, true, false, 0));
        for (int i = 1; i <= 8; i++) {
            expect(i >= 6 ? 350 : i >= 3 ? 160 : 50,
                    p.delay(true, false, false, false, true, 0));
        }
        expect(100, p.delay(true, true, false, false, true, 0));
        expect(50, p.delay(true, false, false, false, false, 0));
        expect(250, p.delay(true, false, true, false, false, 0));
        expect(650, p.delay(false, false, false, false, false, 0));
        expect(60, p.delay(false, true, false, false, false, 500));
        System.out.println("PASS PreviewPacer");
    }
}
