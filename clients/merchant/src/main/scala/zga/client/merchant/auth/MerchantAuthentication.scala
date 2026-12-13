package zga.client.merchant.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import io.grpc.CallCredentials
import zga.auth.Credentials

object MerchantAuthentication {

  // every Merchant API service uses the same host and scope, see e.g.
  // https://github.com/googleapis/google-cloud-java/blob/v1.93.0/java-shopping-merchant-accounts/google-shopping-merchant-accounts/src/main/java/com/google/shopping/merchant/accounts/v1/stub/AccountsServiceStubSettings.java#L126
  val scopes = List(
    "https://www.googleapis.com/auth/content",
  )

  def apply(credentials: Credentials): MerchantAuthentication = {
    new MerchantAuthentication(credentials)
  }

  def fromGoogle(credentials: GoogleAuthCredentials): MerchantAuthentication = {
    apply(Credentials.create(credentials, scopes))
  }
}

final class MerchantAuthentication(credentials: Credentials) {

  private[client] def callCredentials: CallCredentials = credentials.callCredentials
}
