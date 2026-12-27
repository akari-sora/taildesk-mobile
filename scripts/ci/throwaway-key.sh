# For CI, to be sourced: a release build stops without a signing key, and CI does not have the published one.
# This makes a key for one job. An APK signed with it is for trying out only and cannot update an installed TailDesk.
TAILDESK_KEYSTORE=$(mktemp -d)/throwaway.keystore
keytool -genkeypair -keystore "$TAILDESK_KEYSTORE" -storepass android -keypass android -alias androiddebugkey \
  -keyalg RSA -keysize 2048 -validity 30 -dname "CN=TailDesk CI throwaway"
export TAILDESK_KEYSTORE
