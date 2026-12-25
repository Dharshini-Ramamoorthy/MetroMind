export const PASSWORD_REQUIREMENTS = [
  { label: "At least 8 characters", test: password => password.length >= 8 },
  { label: "At least one uppercase letter", test: password => /[A-Z]/.test(password) },
  { label: "At least one lowercase letter", test: password => /[a-z]/.test(password) },
  { label: "At least one number", test: password => /[0-9]/.test(password) },
  { label: "At least one special character", test: password => /[^A-Za-z0-9]/.test(password) },
  { label: "No more than 40 characters", test: password => password.length <= 40 },
];

export const PASSWORD_POLICY_MESSAGE =
  "Password must be 8-40 characters and include uppercase and lowercase letters, a number, and a special character.";

export function isPasswordValid(password) {
  return PASSWORD_REQUIREMENTS.every(rule => rule.test(password));
}

export function getPasswordChecks(password) {
  return PASSWORD_REQUIREMENTS.map(rule => [rule.label, rule.test(password)]);
}
