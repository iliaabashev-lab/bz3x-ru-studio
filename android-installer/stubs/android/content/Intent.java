package android.content;

/** Compile-only заглушка android.content.Intent (только читаемые extra). В helper.dex не попадает. */
public class Intent {
    public Intent() {
    }

    public int getIntExtra(String name, int defaultValue) {
        return defaultValue;
    }

    public String getStringExtra(String name) {
        return null;
    }
}
