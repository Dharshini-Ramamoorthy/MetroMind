package com.kce.kmrl.user.util;

public final class PasswordPolicy {

    public static final String MESSAGE =
            "Password must be 8-40 characters and include at least one uppercase letter, one lowercase letter, one number, and one special character.";

    private PasswordPolicy() {
    }

    public static boolean isValid(String password) {
        return password != null
                && password.length() >= 8
                && password.length() <= 40
                && password.matches(".*[A-Z].*")
                && password.matches(".*[a-z].*")
                && password.matches(".*[0-9].*")
                && password.matches(".*[^A-Za-z0-9].*");
    }

    public static void validate(String password) {
        if (!isValid(password)) {
            throw new IllegalArgumentException(MESSAGE);
        }
    }
}
