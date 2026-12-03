# JavaSteam RPC services, handlers, packet headers, and Protobuf builders.
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses
-keepclassmembers class * extends in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.UnifiedService {
    public <init>(...);
}
-keepclassmembers class * extends in.dragonbra.javasteam.steam.handlers.ClientMsgHandler {
    public <init>(...);
}
-keepclassmembers class * extends in.dragonbra.javasteam.steam.handlers.steamfriends.cache.Account {
    public <init>(...);
}
-keepclassmembers class * implements in.dragonbra.javasteam.base.ISteamSerializable {
    public <init>(...);
}
-keep class in.dragonbra.javasteam.generated.MsgHdrProtoBuf {
    public <init>(...);
}
-keep class in.dragonbra.javasteam.generated.MsgGCHdrProtoBuf {
    public <init>(...);
}
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage {
    *** bitField*;
    *** *_;
    *** get*(...);
    void set*(...);
    boolean has*(...);
    *** clear*(...);
    *** add*(...);
    public static ** getDefaultInstance();
    public static ** newBuilder(...);
    public static ** parseFrom(...);
    public static com.google.protobuf.Descriptors$Descriptor getDescriptor();
    protected com.google.protobuf.GeneratedMessage$FieldAccessorTable internalGetFieldAccessorTable();
}
-keepclassmembers class * extends com.google.protobuf.GeneratedMessage$Builder {
    *** bitField*;
    *** *_;
    *** get*(...);
    *** set*(...);
    boolean has*(...);
    *** clear*(...);
    *** add*(...);
    public static com.google.protobuf.Descriptors$Descriptor getDescriptor();
    protected com.google.protobuf.GeneratedMessage$FieldAccessorTable internalGetFieldAccessorTable();
}
-keepclassmembers class * implements com.google.protobuf.Internal$EnumLite {
    public static ** valueOf(int);
    public static ** forNumber(int);
}
-keepclassmembers class in.dragonbra.javasteam.enums.** {
    ** code;
    public static ** from(...);
}

# Keep JavaSteam / Protobuf reflective lookup targets.
-keep class com.google.protobuf.DescriptorMessageInfoFactory {
    public static com.google.protobuf.DescriptorMessageInfoFactory getInstance();
}
-keep class com.google.protobuf.UnknownFieldSetSchema {
    <init>(...);
}
-keep class com.google.protobuf.ExtensionRegistry {
    public static com.google.protobuf.ExtensionRegistry getEmptyRegistry();
    public static com.google.protobuf.ExtensionRegistry newInstance();
}

# BouncyCastle provider and algorithms used by JavaSteam CryptoHelper / RSACrypto / digests,
# plus BKS KeyStore and TLS/cert parsing after BC registration.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.util.AlgorithmProvider { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.BC** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.bc.** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.PKCS12** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.pkcs12.** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DES** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ARC4** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DSA** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DH** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dh.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.ec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jce.provider.PKIXCertPathValidatorSpi* { *; }
-keep class org.bouncycastle.jce.provider.PKIXCertPathBuilderSpi* { *; }
-keep class org.bouncycastle.jce.provider.CertStoreCollectionSpi { *; }
-keep class org.bouncycastle.jce.provider.X509CertParser { *; }
-keep class org.bouncycastle.jce.provider.X509CRLParser { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512** { *; }
-keep class org.bouncycastle.jcajce.provider.drbg.DRBG** { *; }

# Desktop/optional references absent on Android runtime.
-dontwarn org.bouncycastle.**
-dontwarn org.spongycastle.**
-dontwarn org.slf4j.**
-dontwarn com.sun.jna.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
