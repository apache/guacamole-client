#!/bin/sh
#
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.
#

#
# Self-contained integration test of the HashiCorp Vault extension of Apache
# Guacamole, against OpenBao and HashiCorp Vault.
#
# Usage: vault-test.sh [--keep] IMAGE [all|openbao|vault]
#        vault-test.sh --cleanup
#
# IMAGE is a local Guacamole image containing the extension to test, either
# built from guacamole-client or derived from such an image. The default,
# "all", tests OpenBao and then HashiCorp Vault.
#
# For each server the script creates its own Docker network and containers:
# the Vault, PostgreSQL, OpenLDAP, guacd, Guacamole and a target machine
# running SSH and RDP. All passwords and tokens are random, existing
# containers are not used or changed, and only random ports on 127.0.0.1 are
# published. Everything is removed afterwards, except images.
#
#   --keep     Do not remove the containers, for debugging
#   --cleanup  Remove everything left by --keep or by a killed run, including
#              the target image. Do not use while another test is running
#
# Requires access to a local Docker daemon, curl, jq and openssl. The first
# run needs network access to download images and Debian packages. Each server
# takes about four minutes, mostly waiting for credentials to expire.
#
# The images can be overridden with OPENBAO_IMAGE, VAULT_IMAGE,
# POSTGRES_IMAGE, GUACD_IMAGE and TARGET_BASE_IMAGE.
#

set -eu
umask 077

OPENBAO_IMAGE=${OPENBAO_IMAGE:-openbao/openbao:2.5}
VAULT_IMAGE=${VAULT_IMAGE:-hashicorp/vault:2.2}
POSTGRES_IMAGE=${POSTGRES_IMAGE:-postgres:17-alpine}
GUACD_IMAGE=${GUACD_IMAGE:-guacamole/guacd:1.6.0}
TARGET_BASE_IMAGE=${TARGET_BASE_IMAGE:-debian:trixie-slim}
TARGET_IMAGE=guacamole-vault-test-target:latest
LABEL=org.apache.guacamole.vault-test

# Names valid only on the private network of a test
VAULT_URI=http://vault:8200
LDAP_URI=ldap://ldap:389
SINK=/tmp/vault-token
MARKERS=/tmp/markers
BASE_DN=dc=test
USERS_DN=ou=users,$BASE_DN
ADMIN_DN=cn=admin,$BASE_DN

KEEP=false
GUAC_IMAGE=
SERVER=
PREFIX=
WORK=
FAILURES=0

log() {
    printf '%s\n' "$*" >&2
}

die() {
    log "ERROR: $*"
    exit 1
}

pass() {
    log "PASS: $*"
}

fail() {
    log "FAIL: $*"
    printf '%s\n' "$*" >> "$WORK/failures"
    FAILURES=$((FAILURES + 1))
}

random() {
    openssl rand -hex "${1:-16}"
}

#
# Docker resources
#

remove_resources() {
    filter=$1
    containers=$(docker ps -aq --filter "label=$filter")
    if [ -n "$containers" ]; then
        docker rm --force --volumes $containers >/dev/null
    fi
    networks=$(docker network ls -q --filter "label=$filter")
    if [ -n "$networks" ]; then
        docker network rm $networks >/dev/null
    fi
}

# Arguments: name, then arguments of "docker create"
create_container() {
    name=$1
    shift
    docker create --name "$PREFIX-$name" --label "$LABEL=$PREFIX" \
        --network "$PREFIX" --network-alias "$name" "$@" >/dev/null ||
        die "Cannot create the $name container"
}

start_container() {
    docker start "$PREFIX-$1" >/dev/null || die "Cannot start the $1 container"
}

# Prints the URL of a port published on the loopback interface
local_url() {
    address=$(docker port "$PREFIX-$1" "$2/tcp" | head -n 1)
    [ -n "$address" ] || die "The $1 container has no published port"
    printf 'http://127.0.0.1:%s' "${address##*:}"
}

wait_for() {
    description=$1
    shift
    count=0
    until "$@" >/dev/null 2>&1; do
        count=$((count + 1))
        [ "$count" -lt 90 ] || die "Timed out waiting for $description"
        sleep 2
    done
}

target_exec() {
    docker exec "$PREFIX-target" "$@"
}

# One image provides both the OpenLDAP server and the SSH and RDP target
build_target_image() {
    log "Building the target image (cached after the first run)"
    docker build --quiet --tag "$TARGET_IMAGE" - >/dev/null <<EOF ||
FROM $TARGET_BASE_IMAGE
RUN apt-get update && \\
    DEBIAN_FRONTEND=noninteractive apt-get install -y \\
        --no-install-recommends curl jq ldap-utils libnss-ldapd \\
        libpam-ldapd nslcd openssh-server openssl slapd ssl-cert \\
        xorgxrdp xrdp && \\
    rm -rf /var/lib/apt/lists/*
EOF
        die "Cannot build the target image"
}

start_ldap() {
    create_container ldap --init --ulimit nofile=4096:4096 \
        --env "LDAP_PASSWORD=$LDAP_PASSWORD" --env "BASE_DN=$BASE_DN" \
        --env "USERS_DN=$USERS_DN" --env "ADMIN_DN=$ADMIN_DN" \
        "$TARGET_IMAGE" sleep infinity
    start_container ldap
    docker exec -i "$PREFIX-ldap" sh -eu -s >/dev/null <<'SETUP' ||
mkdir -p /run/slapd /var/lib/ldap-test

cat > /etc/ldap/test-slapd.conf <<EOF
include /etc/ldap/schema/core.schema
include /etc/ldap/schema/cosine.schema
include /etc/ldap/schema/nis.schema
include /etc/ldap/schema/inetorgperson.schema
modulepath /usr/lib/ldap
moduleload back_mdb
database mdb
suffix "$BASE_DN"
rootdn "$ADMIN_DN"
rootpw "$LDAP_PASSWORD"
directory /var/lib/ldap-test
access to attrs=userPassword by anonymous auth by * none
access to * by * read
EOF
slapd -f /etc/ldap/test-slapd.conf -h 'ldap:/// ldapi:///'

{
    printf 'dn: %s\nobjectClass: dcObject\nobjectClass: organization\n' \
        "$BASE_DN"
    printf 'dc: %s\no: test\n\n' "${BASE_DN#dc=}"
    printf 'dn: %s\nobjectClass: organizationalUnit\nou: users\n' "$USERS_DN"
    uid=20001
    for user in staticuser libuser; do
        printf '\ndn: uid=%s,%s\n' "$user" "$USERS_DN"
        printf 'objectClass: inetOrgPerson\nobjectClass: posixAccount\n'
        printf 'uid: %s\ncn: %s\nsn: %s\n' "$user" "$user" "$user"
        printf 'userPassword: %s\n' "$(openssl rand -hex 16)"
        printf 'uidNumber: %s\ngidNumber: 100\n' "$uid"
        printf 'homeDirectory: /tmp\nloginShell: /bin/sh\n'
        uid=$((uid + 1))
    done
} | ldapadd -x -H ldap://127.0.0.1 -D "$ADMIN_DN" -w "$LDAP_PASSWORD"
SETUP
        die "Cannot configure the OpenLDAP container"
}

start_target() {
    create_container target --init \
        --env "KV_PASSWORD=$KV_PASSWORD" --env "BASE_DN=$BASE_DN" \
        --env "LDAP_URI=$LDAP_URI" --env "MARKERS=$MARKERS" \
        "$TARGET_IMAGE" sleep infinity
    start_container target
    docker exec -i "$PREFIX-target" sh -eu -s >/dev/null <<'SETUP' ||
mkdir -p "$MARKERS" /run/nslcd /run/sshd /run/xrdp
chmod 1777 "$MARKERS"
chown nslcd:nslcd /run/nslcd

# Accounts of the LDAP server can log in to this machine
printf 'uid nslcd\ngid nslcd\nuri %s\nbase %s\n' "$LDAP_URI" "$BASE_DN" \
    > /etc/nslcd.conf
sed -i -E 's/^(passwd|group|shadow):.*/\1: files ldap/' /etc/nsswitch.conf
nslcd

for user in kv guacadmin otp; do
    useradd --create-home --shell /bin/sh "$user"
done
printf 'kv:%s\n' "$KV_PASSWORD" | chpasswd

cat > /usr/local/bin/verify-otp <<'EOF'
#!/bin/sh
[ "${PAM_USER:-}" = otp ] || exit 1
IFS= read -r otp || [ -n "$otp" ] || exit 1
response=$(/usr/bin/jq -n --arg otp "$otp" '{otp: $otp}' |
    /usr/bin/curl --silent --fail --max-time 30 --data-binary @- \
        http://vault:8200/v1/ssh/verify) || exit 1
printf '%s' "$response" |
    /usr/bin/jq -e '.data.username == "otp"' >/dev/null
EOF
cat > /usr/local/bin/rdp-marker <<EOF
#!/bin/sh
printf '%s' "\$PAM_USER" > "$MARKERS/rdp-\$PAM_USER"
EOF
chmod 755 /usr/local/bin/verify-otp /usr/local/bin/rdp-marker

sed -i '0,/^@include common-auth/s||auth sufficient pam_exec.so expose_authtok /usr/local/bin/verify-otp\n&|' \
    /etc/pam.d/sshd
grep -q verify-otp /etc/pam.d/sshd
sed -i '1a account optional pam_exec.so /usr/local/bin/rdp-marker' \
    /etc/pam.d/xrdp-sesman

: > /etc/ssh/trusted_ca.pub
chmod 644 /etc/ssh/trusted_ca.pub
cat > /etc/ssh/sshd_config.d/00-test.conf <<EOF
PasswordAuthentication yes
KbdInteractiveAuthentication no
UsePAM yes
TrustedUserCAKeys /etc/ssh/trusted_ca.pub
PerSourcePenalties no
EOF
/usr/sbin/sshd

sed -i '0,/^autorun=.*/s//autorun=Xorg/' /etc/xrdp/xrdp.ini
xrdp-sesman
xrdp
SETUP
        die "Cannot configure the target container"
}

start_vault() {
    ROOT_TOKEN=$(random 24)
    case "$SERVER" in
        openbao)
            create_container vault --publish 127.0.0.1::8200 \
                --env "BAO_DEV_ROOT_TOKEN_ID=$ROOT_TOKEN" "$OPENBAO_IMAGE"
            ;;
        vault)
            create_container vault --publish 127.0.0.1::8200 --cap-add IPC_LOCK \
                --env "VAULT_DEV_ROOT_TOKEN_ID=$ROOT_TOKEN" "$VAULT_IMAGE"
            ;;
    esac
    start_container vault
    VAULT_ADDR=$(local_url vault 8200)
    wait_for "the $SERVER server" vault_api GET auth/token/lookup-self
}

start_database() {
    DB_PASSWORD=$(random)
    create_container postgres --env "POSTGRES_PASSWORD=$DB_PASSWORD" \
        --env POSTGRES_DB=guacamole_db "$POSTGRES_IMAGE"
    start_container postgres
    # The temporary server used during initialization does not listen on TCP
    wait_for PostgreSQL docker exec "$PREFIX-postgres" \
        pg_isready --host 127.0.0.1
    docker run --rm --entrypoint /opt/guacamole/bin/initdb.sh "$GUAC_IMAGE" \
        --postgresql > "$WORK/schema.sql" || die "Cannot get the schema"
    docker exec -i "$PREFIX-postgres" psql --quiet --set ON_ERROR_STOP=1 \
        --username postgres --dbname guacamole_db < "$WORK/schema.sql" \
        >/dev/null || die "Cannot create the Guacamole database"
}

# Determines how the image enables the extension
inspect_guacamole_image() {
    docker image inspect "$GUAC_IMAGE" >/dev/null 2>&1 ||
        die "No local image named $GUAC_IMAGE"
    image_info=$(docker run --rm --entrypoint /bin/sh "$GUAC_IMAGE" -c '
        home=${GUACAMOLE_HOME:-/etc/guacamole}
        if ls "$home"/extensions/*vault-hv*.jar >/dev/null 2>&1; then
            enable=false
        elif [ -d /opt/guacamole/environment/HV_ ]; then
            enable=true
        else
            exit 1
        fi
        printf "%s %s:%s %s" "$enable" "$(id -u)" "$(id -g)" "$home"') ||
        die "$GUAC_IMAGE does not contain the HashiCorp Vault extension"
    ENABLE_HV=${image_info%% *}
    image_info=${image_info#* }
    IMAGE_OWNER=${image_info%% *}
    IMAGE_HOME=${image_info#* }
}

# Replaces the Guacamole container. Arguments: authentication mode (token, sink
# or userpass), its value, and "database" to take the database credentials
# from the Vault
start_guacamole() {
    auth_mode=$1
    auth_value=$2
    database=${3:-}
    docker rm --force --volumes "$PREFIX-guacamole" >/dev/null 2>&1 || true

    rm -rf "$WORK/home"
    mkdir "$WORK/home"
    {
        printf 'vault-uri: %s\n' "$VAULT_URI"
        printf 'vault-allow-user-config: true\n'
        printf 'vault-token-renewal-delay: 5000\n'
        printf 'vault-ssh-type: ec\n'
        case "$auth_mode" in
            token) printf 'vault-token: %s\n' "$auth_value" ;;
            sink) printf 'vault-token: %s\n' "$SINK" ;;
            userpass)
                printf 'vault-username: guacamole\n'
                printf 'vault-password: %s\n' "$auth_value"
                ;;
        esac
        if [ -n "$database" ]; then
            printf 'extension-priority: hashicorp-vault, *\n'
        fi
    } > "$WORK/home/guacamole.properties"
    {
        printf 'TEST_USERNAME: vault://kv1/users/kv/username\n'
        printf 'TEST_PASSWORD: vault://kv1/users/kv/password\n'
    } > "$WORK/home/vault-token-mapping.yml"

    set -- --publish 127.0.0.1::8080 \
        --env GUACD_HOSTNAME=guacd --env GUACD_PORT=4822 \
        --env POSTGRESQL_HOSTNAME=postgres \
        --env POSTGRESQL_DATABASE=guacamole_db \
        --env OPENID_ENABLED=false
    if [ -n "$database" ]; then
        {
            printf 'postgresql-username: vault://db/creds/guacamole/username\n'
            printf 'postgresql-password: vault://db/creds/guacamole/password\n'
        } > "$WORK/home/guacamole.properties.vlt"
        set -- "$@" --env POSTGRESQL_ENABLED=true
    else
        set -- "$@" --env POSTGRESQL_USERNAME=postgres \
            --env "POSTGRESQL_PASSWORD=$DB_PASSWORD"
    fi
    if [ "$ENABLE_HV" = true ]; then
        set -- "$@" --env HV_ENABLED=true
    fi
    create_container guacamole "$@" "$GUAC_IMAGE"

    # Guacamole may run as an unprivileged user, which must read these files
    chmod 755 "$WORK/home"
    chmod 644 "$WORK/home"/*
    docker cp "$WORK/home/." "$PREFIX-guacamole:$IMAGE_HOME" ||
        die "Cannot copy the Guacamole configuration"
    if [ "$auth_mode" = sink ]; then
        # The extension requires a sink readable only by the Guacamole user
        printf '%s' "$auth_value" > "$WORK/${SINK##*/}"
        tar -C "$WORK" --create --mode=600 --numeric-owner \
            --owner="${IMAGE_OWNER%:*}" --group="${IMAGE_OWNER#*:}" \
            "${SINK##*/}" |
            docker cp --archive - "$PREFIX-guacamole:${SINK%/*}" ||
            die "Cannot copy the token sink"
    fi
    start_container guacamole
    GUAC_URL="$(local_url guacamole 8080)/guacamole"

    count=0
    until guac_login >/dev/null 2>&1; do
        count=$((count + 1))
        if [ "$count" -ge 90 ] || [ "$(docker inspect \
            --format '{{.State.Running}}' "$PREFIX-guacamole")" != true ]; then
            docker logs --tail 40 "$PREFIX-guacamole" >&2
            die "Guacamole did not start"
        fi
        sleep 2
    done
}

#
# REST APIs
#

# Arguments: method, path, optional JSON body. The response is in $WORK/vault
vault_api() {
    method=$1
    path=$2
    shift 2
    if [ "$#" -gt 0 ]; then
        set -- --header 'Content-Type: application/json' --data-binary "$1"
    fi
    curl --silent --show-error --fail-with-body --max-time 60 \
        --header "X-Vault-Token: $ROOT_TOKEN" --request "$method" "$@" \
        "$VAULT_ADDR/v1/$path" > "$WORK/vault"
}

# vault_api, aborting the test on failure
vault_setup() {
    if ! vault_api "$@"; then
        cat "$WORK/vault" >&2
        die "$SERVER request failed: $1 $2"
    fi
}

# Arguments: user, password
guac_login_as() {
    curl --silent --show-error --fail --max-time 60 \
        --data-urlencode "username=$1" --data-urlencode "password=$2" \
        "$GUAC_URL/api/tokens" > "$WORK/login" || return 1
    GUAC_TOKEN=$(jq -er .authToken < "$WORK/login") || return 1
    DATASOURCE=$(jq -er .dataSource < "$WORK/login") || return 1
}

guac_login() {
    guac_login_as guacadmin "$ADMIN_PASSWORD"
}

# Arguments: method, path, optional JSON body. The response is in $WORK/guac
guac_api() {
    method=$1
    path=$2
    shift 2
    if [ "$#" -gt 0 ]; then
        set -- --header 'Content-Type: application/json' --data-binary "$1"
    fi
    curl --silent --show-error --fail --max-time 60 --request "$method" "$@" \
        "$GUAC_URL/api/session/data/$DATASOURCE/$path?token=$GUAC_TOKEN" \
        > "$WORK/guac"
}

guac_setup() {
    guac_api "$@" || die "Guacamole request failed: $1 $2"
}

#
# Vault contents
#

# Arguments: token variable name, policy, TTL
create_token() {
    vault_setup POST auth/token/create "$(jq -n --arg policy "$2" \
        --arg ttl "$3" '{policies: [$policy], ttl: $ttl, renewable: false}')"
    eval "$1=\$(jq -er .auth.client_token < \"\$WORK/vault\")"
}

# Arguments: name, policy
create_userpass() {
    vault_setup POST "auth/userpass/users/$1" "$(jq -n \
        --arg password "$USERPASS_PASSWORD" --arg policy "$2" \
        '{password: $password, token_policies: [$policy],
          token_ttl: "30s", token_max_ttl: "10m"}')"
}

write_policy() {
    vault_setup PUT "sys/policies/acl/$1" \
        "$(jq -n --arg policy "$2" '{policy: $policy}')"
}

# Arguments: path, type, optional options
mount_engine() {
    vault_setup POST "sys/mounts/$1" "$(jq -n --arg type "$2" \
        --argjson options "${3:-null}" '{type: $type, options: $options}')"
}

setup_kv() {
    mount_engine kv1 kv '{"version":"1"}'
    mount_engine kv2 kv '{"version":"2"}'
    mount_engine scoped kv '{"version":"1"}'
    account=$(jq -n --arg password "$KV_PASSWORD" \
        '{username: "kv", password: $password}')
    vault_setup POST kv1/users/kv "$account"
    vault_setup POST kv1/users/guacadmin "$account"
    vault_setup POST kv1/hosts/target "$account"
    vault_setup POST scoped/users/kv "$account"
    # A new KV version 2 engine can refuse writes for a moment
    wait_for "KV version 2" vault_api POST kv2/data/users/kv \
        "$(printf '%s' "$account" | jq '{data: .}')"
    vault_setup POST kv1/gateways/gateway.test '{"value":"gateway-ok"}'
    vault_setup POST kv1/users/gateway-user '{"value":"gateway-user-ok"}'
    vault_setup POST kv1/case '{"value":"MixedCase"}'

    write_policy guacamole '
        path "kv1/*" { capabilities = ["read"] }
        path "kv2/data/*" { capabilities = ["read"] }
        path "ldap/*" { capabilities = ["read", "create", "update"] }
        path "ssh/*" { capabilities = ["read", "create", "update"] }
        path "db/*" { capabilities = ["read"] }'
    write_policy scoped 'path "scoped/*" { capabilities = ["read"] }'

    vault_setup POST sys/auth/userpass '{"type":"userpass"}'
    create_userpass guacamole guacamole
    create_userpass scoped scoped
}

setup_ldap_engine() {
    mount_engine ldap ldap
    vault_setup POST ldap/config "$(jq -n --arg url "$LDAP_URI" \
        --arg dn "$ADMIN_DN" --arg password "$LDAP_PASSWORD" \
        --arg userdn "$USERS_DN" '
        {schema: "openldap", url: $url, binddn: $dn, bindpass: $password,
         userdn: $userdn, userattr: "uid"}')"
    vault_setup POST ldap/static-role/static "$(jq -n \
        --arg dn "uid=staticuser,$USERS_DN" \
        '{username: "staticuser", dn: $dn, rotation_period: "1h"}')"
    creation=$(printf '%s\n' "dn: uid={{.Username}},$USERS_DN" \
        'objectClass: inetOrgPerson' 'objectClass: posixAccount' \
        'uid: {{.Username}}' 'cn: {{.Username}}' 'sn: {{.Username}}' \
        'userPassword: {{.Password}}' 'uidNumber: 29999' 'gidNumber: 100' \
        'homeDirectory: /tmp' 'loginShell: /bin/sh')
    deletion=$(printf 'dn: uid={{.Username}},%s\nchangetype: delete' \
        "$USERS_DN")
    vault_setup POST ldap/role/dynamic "$(jq -n --arg create "$creation" \
        --arg delete "$deletion" '
        {creation_ldif: $create, deletion_ldif: $delete,
         username_template: "v_{{.RoleName}}_{{random 6}}",
         default_ttl: "1h", max_ttl: "1h"}')"
    vault_setup POST ldap/library/accounts \
        '{"service_account_names":["libuser"],"ttl":"1h","max_ttl":"1h"}'
}

setup_ssh_engine() {
    mount_engine ssh ssh
    vault_setup POST ssh/config/ca '{"generate_signing_key":true}'
    jq -er .data.public_key < "$WORK/vault" |
        docker exec -i "$PREFIX-target" sh -c 'cat > /etc/ssh/trusted_ca.pub'
    vault_setup POST ssh/roles/cert '{"key_type":"ca",
        "allow_user_certificates":true,"allowed_users":"*","max_ttl":"30m",
        "allowed_extensions":"permit-pty"}'
    vault_setup POST ssh/roles/otp \
        '{"key_type":"otp","default_user":"otp","cidr_list":"0.0.0.0/0"}'
    vault_setup POST ssh/config/zeroaddress '{"roles":"otp"}'
}

setup_database_engine() {
    mount_engine db database
    vault_setup POST db/config/guacamole "$(jq -n --arg password \
        "$DB_PASSWORD" '
        {plugin_name: "postgresql-database-plugin",
         connection_url: ("postgresql://{{username}}:{{password}}"
             + "@postgres:5432/guacamole_db?sslmode=disable"),
         allowed_roles: "guacamole", username: "postgres",
         password: $password, username_template: "vaultdb_{{random 8}}"}')"
    vault_setup POST db/roles/guacamole "$(jq -n '
        {db_name: "guacamole", default_ttl: "30s", max_ttl: "15m",
         creation_statements: [
           "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '\''{{password}}'\'' VALID UNTIL '\''{{expiration}}'\'';",
           "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO \"{{name}}\";",
           "GRANT SELECT, USAGE ON ALL SEQUENCES IN SCHEMA public TO \"{{name}}\";",
           "GRANT USAGE ON SCHEMA public TO \"{{name}}\";"
         ],
         revocation_statements: [
           "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '\''{{name}}'\'';",
           "REASSIGN OWNED BY \"{{name}}\" TO CURRENT_USER;",
           "DROP OWNED BY \"{{name}}\";",
           "DROP ROLE IF EXISTS \"{{name}}\";"
         ]}')"
}

#
# Guacamole connections
#

# Arguments: name, protocol, parameters, parent, attributes. Sets CONNECTION
create_connection() {
    attributes=${5:-}
    [ -n "$attributes" ] || attributes='{}'
    guac_login || die "Cannot log in to create connections"
    guac_setup POST connections "$(jq -n --arg name "$1" --arg protocol "$2" \
        --argjson parameters "$3" --arg parent "${4:-ROOT}" \
        --argjson attributes "$attributes" '
        {name: $name, protocol: $protocol, parentIdentifier: $parent,
         parameters: $parameters, attributes: $attributes}')"
    CONNECTION=$(jq -er .identifier "$WORK/guac")
}

# Creates an SSH connection writing a marker file once logged in. Arguments:
# name, username, password, extra parameters, text for the marker (by default
# the user), parent, attributes. Sets CONNECTION and MARKER
create_ssh() {
    MARKER="$MARKERS/$(random 8)"
    if [ -n "${5:-}" ]; then
        command="printf %s '$5' > $MARKER; sleep 30"
    else
        command="id -un | tr -d '\\n' > $MARKER; sleep 30"
    fi
    extra=${4:-}
    [ -n "$extra" ] || extra='{}'
    create_connection "$1" ssh "$(jq -n --arg username "$2" \
        --arg password "$3" --argjson extra "$extra" \
        --arg command "$command" '
        {hostname: "target", port: "22", username: $username,
         password: $password, command: $command} + $extra')" \
        "${6:-ROOT}" "${7:-}"
}

# Arguments: name, parent, attributes. Sets GROUP
create_group() {
    attributes=${3:-}
    [ -n "$attributes" ] || attributes='{}'
    guac_login || die "Cannot log in to create connection groups"
    guac_setup POST connectionGroups "$(jq -n --arg name "$1" \
        --arg parent "$2" --argjson attributes "$attributes" '
        {name: $name, parentIdentifier: $parent, type: "ORGANIZATIONAL",
         attributes: $attributes}')"
    GROUP=$(jq -er .identifier < "$WORK/guac")
}

open_tunnel() {
    curl --silent --show-error --fail --max-time 60 \
        --cookie-jar "$WORK/cookies" --dump-header "$WORK/headers" \
        --output "$WORK/tunnel" \
        --data-urlencode "token=$GUAC_TOKEN" \
        --data-urlencode "GUAC_DATA_SOURCE=$DATASOURCE" \
        --data-urlencode "GUAC_ID=$1" \
        --data 'GUAC_TYPE=c&GUAC_WIDTH=800&GUAC_HEIGHT=600&GUAC_DPI=96' \
        --data 'GUAC_IMAGE=image%2Fpng' \
        "$GUAC_URL/tunnel?connect" || return 1
    TUNNEL_UUID=$(cat "$WORK/tunnel")
    TUNNEL_TOKEN=$(awk 'tolower($1) == "guacamole-tunnel-token:" {
        gsub("\r", "", $2); print $2 }' "$WORK/headers")
    [ -n "$TUNNEL_UUID" ] && [ -n "$TUNNEL_TOKEN" ]
}

read_tunnel() {
    status=0
    curl --silent --no-buffer --max-time "$1" --cookie "$WORK/cookies" \
        --header "Guacamole-Tunnel-Token: $TUNNEL_TOKEN" \
        "$GUAC_URL/tunnel?read:$TUNNEL_UUID:0" >/dev/null || status=$?
    [ "$status" -eq 0 ] || [ "$status" -eq 28 ]
}

close_tunnel() {
    curl --silent --max-time 60 --output /dev/null --cookie "$WORK/cookies" \
        --header "Guacamole-Tunnel-Token: $TUNNEL_TOKEN" \
        --data-binary '10.disconnect;' \
        "$GUAC_URL/tunnel?write:$TUNNEL_UUID" || true
}

library_available() {
    vault_api GET ldap/library/accounts/status &&
        jq -e ".data.libuser.available == $1" < "$WORK/vault" >/dev/null
}

# Connects and waits for the marker file. Arguments: label, expected content
# (a shell pattern), and optionally "library" to also verify the check-out and
# check-in of the service account, or "test-user" to connect as that user.
# Uses CONNECTION and MARKER
check() {
    label=$1
    expected=$2
    option=${3:-}
    if [ "$option" = test-user ]; then
        guac_login_as test-user "$USER_PASSWORD" || {
            fail "$label: cannot log in as the test user"
            return 0
        }
    else
        guac_login || die "Cannot log in before $label"
    fi
    target_exec rm -f "$MARKER"
    actual=
    if open_tunnel "$CONNECTION"; then
        deadline=$(($(date +%s) + 20))
        # The server can end a read request early, so keep reading
        while [ "$(date +%s)" -lt "$deadline" ]; do
            read_tunnel 2 || break
            actual=$(target_exec cat "$MARKER" 2>/dev/null) || actual=
            [ -z "$actual" ] || break
            sleep 1
        done
        if [ "$option" = library ] && ! library_available false; then
            fail "$label: account not checked out during the connection"
        fi
        close_tunnel
    fi
    case "$actual" in
        $expected)
            pass "$label"
            ;;
        *)
            fail "$label"
            log "  expected \"$expected\", got \"$actual\""
            grep -i '^guacamole-error-message' "$WORK/headers" >&2 || true
            docker logs --tail 200 "$PREFIX-guacamole" 2>&1 |
                grep -E 'WARN|ERROR' | tail -n 5 >&2 || true
            ;;
    esac
    if [ "$option" = library ]; then
        count=0
        until library_available true; do
            count=$((count + 1))
            if [ "$count" -ge 30 ]; then
                fail "$label: account not checked in after the connection"
                return 0
            fi
            sleep 1
        done
        pass "$label check-in"
    fi
}

#
# Tests
#

KV_USER='${vault://kv1/users/kv/username}'
KV_PASS='${vault://kv1/users/kv/password}'

# Arguments: label, token expression, expected value
check_value() {
    create_ssh "$1" "$KV_USER" "$KV_PASS" '' "$2"
    check "$1" "$3"
}

test_token_substitution() {
    create_ssh kv1 "$KV_USER" "$KV_PASS"
    kv1=$CONNECTION kv1_marker=$MARKER
    check "KV version 1" kv

    create_ssh kv2 '${vault://kv2/users/kv/username}' \
        '${vault://kv2/users/kv/password}'
    kv2=$CONNECTION kv2_marker=$MARKER
    check "KV version 2" kv

    create_ssh sub-username kv '${vault://kv1/users/{USERNAME}/password}'
    check "{USERNAME} placeholder" kv

    create_ssh sub-nested '${vault://kv1/users/{GUAC_USERNAME}/username}' \
        '${vault://kv1/users/{USERNAME}/password}'
    check "{GUAC_USERNAME} and {USERNAME} taken from the Vault" kv

    create_ssh sub-hostname "$KV_USER" \
        '${vault://kv1/hosts/{HOSTNAME}/password}'
    check "{HOSTNAME} placeholder" kv

    create_ssh sub-gateway "$KV_USER" "$KV_PASS" \
        '{"gateway-hostname":"gateway.test","gateway-username":"gateway-user"}' \
        '${vault://kv1/gateways/{GATEWAY}/value} ${vault://kv1/users/{GATEWAY_USER}/value}'
    check "{GATEWAY} and {GATEWAY_USER} placeholders" \
        "gateway-ok gateway-user-ok"

    check_value ":LOWER modifier" '${vault://kv1/case/value:LOWER}' mixedcase
    check_value ":UPPER modifier" '${vault://kv1/case/value:UPPER}' MIXEDCASE
    check_value ":OPTIONAL modifier" \
        '[${vault://kv1/case/value:OPTIONAL}-${vault://kv1/case/none:OPTIONAL}]' \
        '\[MixedCase-\]'
    check_value "escaped token" '$${vault://kv1/case/value}' \
        '\${vault://kv1/case/value}'

    create_ssh mapped '${TEST_USERNAME}' '${TEST_PASSWORD}'
    mapped=$CONNECTION mapped_marker=$MARKER
    check "token mapping" kv
}

test_rdp() {
    for source in KV mapping; do
        case "$source" in
            KV) user=$KV_USER password=$KV_PASS ;;
            *) user='${TEST_USERNAME}' password='${TEST_PASSWORD}' ;;
        esac
        create_connection "rdp-$source" rdp "$(jq -n --arg username "$user" \
            --arg password "$password" '
            {hostname: "target", port: "3389", username: $username,
             password: $password, security: "any", "ignore-cert": "true"}')"
        MARKER="$MARKERS/rdp-kv"
        check "RDP with $source credentials" kv
    done
}

test_scoped_configuration() {
    scoped_user='${vault://scoped/users/kv/username}'
    scoped_password='${vault://scoped/users/kv/password}'
    token_attributes=$(jq -n --arg uri "$VAULT_URI" --arg token \
        "$SCOPED_TOKEN" '{"hv-uri": $uri, "hv-token": $token}')

    create_group token-group ROOT "$token_attributes"
    create_group child-group "$GROUP"
    create_ssh group-token "$scoped_user" "$scoped_password" '' '' "$GROUP"
    check "inherited connection group token" kv

    create_group userpass-group ROOT "$(jq -n --arg uri "$VAULT_URI" \
        --arg password "$USERPASS_PASSWORD" \
        '{"hv-uri": $uri, "hv-username": "scoped",
          "hv-password": $password}')"
    create_ssh group-userpass "$scoped_user" "$scoped_password" '' '' "$GROUP"
    check "connection group username and password" kv

    create_ssh user-config "$scoped_user" "$scoped_password" '' '' ROOT \
        '{"hv-user-config-enabled":"true"}'
    USER_PASSWORD=$(random)
    guac_setup POST users "$(printf '%s' "$token_attributes" |
        jq --arg password "$USER_PASSWORD" \
            '{username: "test-user", password: $password, attributes: .}')"
    guac_setup POST userGroups '{"identifier":"test-users","attributes":{}}'
    guac_setup PATCH userGroups/test-users/memberUsers \
        '[{"op":"add","path":"/","value":"test-user"}]'
    guac_setup PATCH userGroups/test-users/permissions "$(jq -n \
        --arg path "/connectionPermissions/$CONNECTION" \
        '[{op: "add", path: $path, value: "READ"}]')"
    check "user Vault configuration" kv test-user
}

test_ldap() {
    create_ssh ldap-static '${vault://ldap/static-cred/static/username}' \
        '${vault://ldap/static-cred/static/password}'
    check "LDAP static credentials" staticuser

    create_ssh ldap-dynamic '${vault://ldap/creds/dynamic/username}' \
        '${vault://ldap/creds/dynamic/password}'
    check "LDAP dynamic credentials" 'v_dynamic_*'

    create_ssh ldap-library '${vault://ldap/library/accounts/username}' \
        '${vault://ldap/library/accounts/password}'
    check "LDAP service account" libuser library
}

# Arguments: label, username, expected user, operation (sign or issue), query
check_certificate() {
    key="\${vault://ssh/$4/cert/private_key$5}"
    certificate="\${vault://ssh/$4/cert/signed_key$5}"
    create_ssh "$1" "$2" '' "$(jq -n --arg key "$key" \
        --arg certificate "$certificate" \
        '{"private-key": $key, "public-key": $certificate}')"
    check "$1" "$3"
}

test_ssh_engine() {
    for operation in sign issue; do
        for query in key_type=ed25519 'key_type=rsa&key_bits=2048' \
            'key_type=ec&key_bits=256'; do
            kind=${query#key_type=}
            check_certificate "SSH $operation ${kind%%&*} certificate" \
                kv kv "$operation" "?$query"
        done
        check_certificate "SSH $operation certificate, vault-ssh-type" \
            kv kv "$operation" ''
    done
    check_certificate "SSH certificate for a Vault username" \
        "$KV_USER" kv sign ''
    check_certificate "SSH certificate for \${GUAC_USERNAME}" \
        '${GUAC_USERNAME}' guacadmin sign ''

    create_ssh ssh-otp '${vault://ssh/creds/otp/username}' \
        '${vault://ssh/creds/otp/password}'
    check "SSH one-time password" otp
}

# Uses the connections of test_token_substitution
test_authentication() {
    create_token sink1 guacamole 30s
    start_guacamole sink "$sink1"
    CONNECTION=$kv1 MARKER=$kv1_marker
    check "token sink" kv
    create_token sink2 guacamole 10m
    printf '%s' "$sink2" |
        docker exec -i "$PREFIX-guacamole" sh -c "cat > $SINK"
    log "Waiting for the first token of the sink to expire"
    sleep 35
    CONNECTION=$kv2 MARKER=$kv2_marker
    check "token sink replacement" kv

    start_guacamole userpass "$USERPASS_PASSWORD"
    CONNECTION=$kv1 MARKER=$kv1_marker
    check "username and password authentication" kv
    log "Waiting beyond the lifetime of the token from the login"
    sleep 35
    CONNECTION=$kv2 MARKER=$kv2_marker
    check "username and password token renewal" kv
}

psql_count() {
    docker exec "$PREFIX-postgres" psql --username postgres \
        --dbname guacamole_db --tuples-only --no-align --command "$1"
}

test_database() {
    setup_database_engine
    start_guacamole token "$app_token" database
    query="SELECT count(*) FROM pg_stat_activity a
        JOIN pg_roles r ON r.rolname = a.usename
        WHERE a.usename LIKE 'vaultdb%'"
    if guac_api GET "connections/$kv1" && [ "$(psql_count "$query")" -gt 0 ]
    then
        pass "database credentials from the Vault"
    else
        fail "database credentials from the Vault"
        return 0
    fi
    CONNECTION=$mapped MARKER=$mapped_marker
    check "connection using database credentials from the Vault" kv

    log "Waiting beyond the lifetime of the first database credentials"
    sleep 35
    # New credentials are only requested when a database connection is opened
    renewed=true
    for attempt in 1 2 3; do
        guac_login && guac_api GET "connections/$kv1" || renewed=false
    done
    if [ "$renewed" = true ] &&
        [ "$(psql_count "$query AND r.rolvaliduntil > now()")" -gt 0 ]; then
        pass "database credential renewal"
    else
        fail "database credential renewal"
    fi
}

#
# Main
#

on_exit() {
    status=$?
    trap - EXIT HUP INT TERM
    if [ "$KEEP" = true ]; then
        log "Keeping the containers of $PREFIX; remove them with --cleanup"
        log "Guacamole: ${GUAC_URL:-not started} (guacadmin/${ADMIN_PASSWORD:-})"
        log "$SERVER: ${VAULT_ADDR:-not started} (token ${ROOT_TOKEN:-})"
    else
        remove_resources "$LABEL=$PREFIX" || status=1
    fi
    rm -rf "$WORK"
    exit "$status"
}

test_server() {
    WORK=$(mktemp -d)
    PREFIX="guac-vault-test-$(random 4)"
    : > "$WORK/failures"
    trap on_exit EXIT
    trap 'exit 1' HUP INT TERM

    inspect_guacamole_image
    build_target_image
    LDAP_PASSWORD=$(random)
    KV_PASSWORD=$(random)
    USERPASS_PASSWORD=$(random)

    log "Starting the $SERVER test environment $PREFIX"
    docker network create --label "$LABEL=$PREFIX" "$PREFIX" >/dev/null ||
        die "Cannot create the test network"
    start_ldap
    start_target
    start_vault
    start_database
    create_container guacd "$GUACD_IMAGE"
    start_container guacd

    setup_kv
    setup_ldap_engine
    setup_ssh_engine
    create_token app_token guacamole 2h
    create_token SCOPED_TOKEN scoped 2h

    # Replace the well known password of the initial administrator
    ADMIN_PASSWORD=guacadmin
    start_guacamole token "$app_token"
    new_password=$(random)
    guac_setup PUT users/guacadmin/password "$(jq -n --arg new "$new_password" \
        '{oldPassword: "guacadmin", newPassword: $new}')"
    ADMIN_PASSWORD=$new_password

    test_token_substitution
    test_rdp
    test_scoped_configuration
    test_ldap
    test_ssh_engine
    test_authentication
    test_database

    if [ "$FAILURES" -gt 0 ]; then
        log "$FAILURES $SERVER test(s) failed:"
        cat "$WORK/failures" >&2
        exit 1
    fi
    log "All $SERVER tests passed"
}

main() {
    usage="Usage: $0 [--keep] IMAGE [all|openbao|vault] | $0 --cleanup"
    for command in docker curl jq openssl awk; do
        command -v "$command" >/dev/null 2>&1 ||
            die "Required command not found: $command"
    done
    docker info >/dev/null 2>&1 || die "Cannot access the Docker daemon"

    case "${1:-}" in
        --cleanup)
            [ "$#" -eq 1 ] || die "$usage"
            remove_resources "$LABEL"
            if docker image inspect "$TARGET_IMAGE" >/dev/null 2>&1; then
                docker image rm "$TARGET_IMAGE" >/dev/null
            fi
            return
            ;;
        --keep) KEEP=true; shift ;;
    esac
    [ "$#" -ge 1 ] && [ "$#" -le 2 ] || die "$usage"
    case "$1" in -*) die "$usage" ;; esac
    GUAC_IMAGE=$1

    case "${2:-all}" in
        openbao|vault)
            SERVER=${2}
            test_server
            ;;
        all)
            # Each test handles the signal itself and removes its containers
            interrupted=false
            trap 'interrupted=true' HUP INT TERM
            keep=
            [ "$KEEP" = false ] || keep=--keep
            results=
            status=0
            for server in openbao vault; do
                log "=== Testing $server ==="
                if sh "$0" $keep "$GUAC_IMAGE" "$server"; then
                    results="$results PASS:$server"
                else
                    results="$results FAIL:$server"
                    status=1
                fi
                [ "$interrupted" = false ] || die "Interrupted"
            done
            log "Results:$results"
            return "$status"
            ;;
        *) die "$usage" ;;
    esac
}

main "$@"
