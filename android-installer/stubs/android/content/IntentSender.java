package android.content;

/**
 * Compile-only заглушка android.content.IntentSender.
 * Конструктор от IIntentSender есть в настоящем классе платформы (скрытый, но public).
 * В helper.dex не попадает.
 */
public class IntentSender {
    public IntentSender(IIntentSender target) {
    }
}
