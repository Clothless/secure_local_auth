import 'package:flutter/services.dart';

/// Result of a Keystore-backed biometric authentication.
///
/// [success] is only true when the native side actually completed a real
/// encrypt operation with the unlocked Keystore cipher (requirement 4.8) —
/// not merely because the OS reported the prompt as dismissed successfully.
class CryptoAuthResult {
  final bool success;
  final String? encryptedToken; // base64, proof the TEE unlocked the key
  final String? error;

  CryptoAuthResult({required this.success, this.encryptedToken, this.error});

  factory CryptoAuthResult.fromMap(Map<dynamic, dynamic> map) {
    return CryptoAuthResult(
      success: map['success'] as bool? ?? false,
      encryptedToken: map['encryptedToken'] as String?,
      error: map['error'] as String?,
    );
  }
}

/// Thin wrapper around the extra native method your fork adds to
/// local_auth_android. Use this alongside the regular `local_auth` package —
/// it doesn't replace it, it adds the compliance-required crypto-backed path.
class CryptoLocalAuth {
  static const MethodChannel _channel = MethodChannel(
    'cryptoauth/methods', // must match the channel name registered in
    // onAttachedToEngine in your patched
    // LocalAuthPlugin.java
  );

  /// Triggers the biometric prompt bound to the Keystore key, and returns a
  /// result that is only successful if the returned cipher really performed
  /// the encryption — i.e. genuine hardware-backed proof of authentication.
  static Future<CryptoAuthResult> authenticate({
    required String title,
    String subtitle = '',
    String negativeButtonText = 'Cancel',
    required String sessionPayload,
  }) async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'authenticateWithCryptoObject',
      {
        'title': title,
        'subtitle': subtitle,
        'negativeButtonText': negativeButtonText,
        'sessionPayload': sessionPayload,
      },
    );

    if (result == null) {
      return CryptoAuthResult(success: false, error: 'No response from platform');
    }
    return CryptoAuthResult.fromMap(result);
  }
}

// --- Example usage in your app ---
//
// final result = await CryptoLocalAuth.authenticate(
//   title: 'Confirm your identity',
//   subtitle: 'Use your fingerprint or face to continue',
//   sessionPayload: currentSessionId, // e.g. a token/session id from your backend
// );
//
// if (result.success) {
//   // send result.encryptedToken to your backend as proof of biometric auth,
//   // or use it locally — either way, this could not have been forged.
// } else {
//   // show result.error to the user / fall back to PIN, per your UX flow
// }