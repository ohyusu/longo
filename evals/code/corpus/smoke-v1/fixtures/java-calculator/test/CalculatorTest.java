public final class CalculatorTest {
    private CalculatorTest() {
    }

    public static void main(String[] args) {
        int actual = Calculator.add(2, 3);
        if (actual != 5) {
            throw new AssertionError("expected 5 but got " + actual);
        }
    }
}
