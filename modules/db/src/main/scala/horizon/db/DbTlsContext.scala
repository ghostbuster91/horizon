package horizon.db

import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.{
  SSLContext,
  SSLContextSpi,
  SSLEngine,
  SSLParameters,
  SSLServerSocketFactory,
  SSLSessionContext,
  SSLSocketFactory,
  TrustManagerFactory
}

import scala.jdk.CollectionConverters.*
import scala.util.Using

import cats.effect.IO
import fs2.io.net.tls.TLSParameters
import skunk.SSL

/** Skunk's [[SSL]] for a [[DbTls]].
  *
  * Verifying the hostname needs one thing Skunk cannot give: fs2 creates its `SSLEngine`
  * without the server's host, and without the host JSSE has no name to check the
  * certificate against. So the `SSLContext` handed to Skunk is wrapped to create every
  * engine for this host and port. JSSE then does the standard check itself (DNS names and
  * IP addresses alike, and sends the name as SNI), switched on by the `HTTPS` endpoint
  * identification algorithm, which applies RFC 2818's rules.
  */
private[db] object DbTlsContext {

  def ssl(config: DbConfig): IO[SSL] =
    config.tls match {
      case DbTls.Disabled             => IO.pure(SSL.None)
      case DbTls.VerifyFull(rootCert) =>
        rootCert
          .fold(IO.blocking(SSLContext.getDefault))(trusting)
          .map(context =>
            SSL
              .fromSSLContext(boundTo(context, config.host, config.port))
              .withTLSParameters(TLSParameters(endpointIdentificationAlgorithm = Some("HTTPS")))
          )
    }

  /** A context trusting exactly the certificates in a PEM file. */
  private def trusting(pem: Path): IO[SSLContext] =
    IO.blocking {
      val certificates =
        Using.resource(Files.newInputStream(pem))(
          CertificateFactory.getInstance("X.509").generateCertificates(_).asScala.toList
        )
      if certificates.isEmpty then
        throw IllegalArgumentException(s"no certificate in $pem, the Postgres root certificate")
      val store = KeyStore.getInstance(KeyStore.getDefaultType)
      store.load(null, null)
      certificates.zipWithIndex.foreach((certificate, index) =>
        store.setCertificateEntry(s"postgres-root-$index", certificate)
      )
      val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
      trust.init(store)
      val context = SSLContext.getInstance("TLS")
      context.init(null, trust.getTrustManagers, null)
      context
    }

  private def boundTo(context: SSLContext, host: String, port: Int): SSLContext =
    new SSLContext(PeerBound(context, host, port), context.getProvider, context.getProtocol) {}

  /** Delegates everything to an initialized context, except that an engine created
    * without a peer is created for `host:port`.
    */
  private final class PeerBound(underlying: SSLContext, host: String, port: Int)
      extends SSLContextSpi {

    protected override def engineInit(
        keyManagers: Array[javax.net.ssl.KeyManager],
        trustManagers: Array[javax.net.ssl.TrustManager],
        random: java.security.SecureRandom
    ): Unit =
      throw UnsupportedOperationException("already initialized")

    protected override def engineCreateSSLEngine(): SSLEngine =
      underlying.createSSLEngine(host, port)

    protected override def engineCreateSSLEngine(peerHost: String, peerPort: Int): SSLEngine =
      underlying.createSSLEngine(peerHost, peerPort)

    protected override def engineGetSocketFactory(): SSLSocketFactory =
      underlying.getSocketFactory

    protected override def engineGetServerSocketFactory(): SSLServerSocketFactory =
      underlying.getServerSocketFactory

    protected override def engineGetClientSessionContext(): SSLSessionContext =
      underlying.getClientSessionContext

    protected override def engineGetServerSessionContext(): SSLSessionContext =
      underlying.getServerSessionContext

    protected override def engineGetDefaultSSLParameters(): SSLParameters =
      underlying.getDefaultSSLParameters

    protected override def engineGetSupportedSSLParameters(): SSLParameters =
      underlying.getSupportedSSLParameters
  }
}
