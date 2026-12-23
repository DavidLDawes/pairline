# App-specific R8 rules. Rules for the Rust bindings ship with :core-bindings.

# Pairing failures are logged with the exception's class name, which is no use
# once R8 has renamed it.
-keepnames class * extends java.lang.Throwable
