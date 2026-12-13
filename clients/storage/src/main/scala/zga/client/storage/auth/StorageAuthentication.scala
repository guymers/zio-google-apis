package zga.client.storage.auth

import com.google.auth.Credentials as GoogleAuthCredentials
import io.grpc.CallCredentials
import zga.auth.Credentials

object StorageAuthentication {

  // https://github.com/googleapis/java-storage/blob/v2.64.1/gapic-google-cloud-storage-v2/src/main/java/com/google/storage/v2/stub/StorageStubSettings.java#L148
  val scopes = List(
    "https://www.googleapis.com/auth/cloud-platform",
    "https://www.googleapis.com/auth/cloud-platform.read-only",
    "https://www.googleapis.com/auth/devstorage.full_control",
    "https://www.googleapis.com/auth/devstorage.read_only",
    "https://www.googleapis.com/auth/devstorage.read_write",
  )

  def apply(credentials: Credentials): StorageAuthentication = {
    new StorageAuthentication(credentials)
  }

  def fromGoogle(credentials: GoogleAuthCredentials): StorageAuthentication = {
    apply(Credentials.create(credentials, scopes))
  }
}

final class StorageAuthentication(credentials: Credentials) {

  private[client] def callCredentials: CallCredentials = credentials.callCredentials
}
