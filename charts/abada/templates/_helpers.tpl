{{/* Chart name and release-scoped names. */}}
{{- define "abada.name" -}}
{{- .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "abada.fullname" -}}
{{- if contains .Chart.Name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{/* Name of a component: abada.component (dict "root" $ "component" "engine") */}}
{{- define "abada.componentName" -}}
{{- printf "%s-%s" (include "abada.fullname" .root) .component | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "abada.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version | replace "+" "_" }}
app.kubernetes.io/name: {{ include "abada.name" .root }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
app.kubernetes.io/part-of: abada
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "abada.selectorLabels" -}}
app.kubernetes.io/name: {{ include "abada.name" .root }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{/* Image reference: abada.image (dict "root" $ "image" .Values.engine.image) */}}
{{- define "abada.image" -}}
{{- $tag := .image.tag | default .root.Values.global.imageTag | default .root.Chart.AppVersion -}}
{{- printf "%s/%s:%s" (trimSuffix "/" .root.Values.global.imageRegistry) .image.repository $tag -}}
{{- end -}}

{{- define "abada.serviceAccountName" -}}
{{- $sa := index .root.Values .component "serviceAccount" -}}
{{- if $sa.create -}}
{{- $sa.name | default (include "abada.componentName" .) -}}
{{- else -}}
{{- $sa.name | default "default" -}}
{{- end -}}
{{- end -}}

{{/* Public origin, e.g. https://abada.example.com */}}
{{- define "abada.origin" -}}
{{- printf "%s://%s" .Values.scheme .Values.host -}}
{{- end -}}

{{/* Keycloak base URL and realm for Studio, derived from the issuer when not set. */}}
{{- define "abada.studioOidcUrl" -}}
{{- if .Values.oidc.studio.url -}}
{{- .Values.oidc.studio.url -}}
{{- else -}}
{{- regexReplaceAll "/realms/[^/]+/?$" .Values.oidc.issuerUri "" -}}
{{- end -}}
{{- end -}}

{{- define "abada.studioOidcRealm" -}}
{{- if .Values.oidc.studio.realm -}}
{{- .Values.oidc.studio.realm -}}
{{- else -}}
{{- regexFind "[^/]+$" (trimSuffix "/" .Values.oidc.issuerUri) -}}
{{- end -}}
{{- end -}}

{{- define "abada.agentTokenUrl" -}}
{{- if .Values.agentWorker.auth.tokenUrl -}}
{{- .Values.agentWorker.auth.tokenUrl -}}
{{- else -}}
{{- printf "%s/protocol/openid-connect/token" (trimSuffix "/" .Values.oidc.issuerUri) -}}
{{- end -}}
{{- end -}}

{{- define "abada.filesEndpoint" -}}
{{- if .Values.rustfs.enabled -}}
{{- printf "http://%s:9000" (include "abada.componentName" (dict "root" . "component" "rustfs")) -}}
{{- else -}}
{{- .Values.files.endpoint -}}
{{- end -}}
{{- end -}}

{{/* Pod-level security context and the hardened container context. */}}
{{- define "abada.podSecurityContext" -}}
{{- toYaml .Values.podSecurityContext -}}
{{- end -}}

{{- define "abada.containerSecurityContext" -}}
{{- toYaml .Values.containerSecurityContext -}}
{{- end -}}

{{- define "abada.imagePullSecrets" -}}
{{- with .Values.global.imagePullSecrets }}
imagePullSecrets:
{{- toYaml . | nindent 2 }}
{{- end }}
{{- end -}}

{{/* Fail early on a configuration the schema cannot express. */}}
{{- define "abada.validate" -}}
{{- if and (not .Values.rustfs.enabled) (not .Values.files.endpoint) -}}
{{- fail "files.endpoint is required unless rustfs.enabled is true" -}}
{{- end -}}
{{- if and .Values.rustfs.enabled (not .Values.rustfs.existingSecret) -}}
{{- fail "rustfs.existingSecret is required when rustfs.enabled is true" -}}
{{- end -}}
{{- if and .Values.agentWorker.enabled (not .Values.agentWorker.auth.existingSecret) -}}
{{- fail "agentWorker.auth.existingSecret is required when agentWorker.enabled is true" -}}
{{- end -}}
{{- if and .Values.oidc.keycloakAdmin.enabled (not .Values.oidc.keycloakAdmin.existingSecret) -}}
{{- fail "oidc.keycloakAdmin.existingSecret is required when oidc.keycloakAdmin.enabled is true" -}}
{{- end -}}
{{- if and .Values.ingress.enabled .Values.gatewayApi.enabled -}}
{{- fail "enable either ingress or gatewayApi, not both" -}}
{{- end -}}
{{- if and .Values.gatewayApi.enabled (not .Values.gatewayApi.parentRefs) -}}
{{- fail "gatewayApi.parentRefs is required when gatewayApi.enabled is true" -}}
{{- end -}}
{{- $sd := .Values.engine.shutdown -}}
{{- if lt (int .Values.engine.terminationGracePeriodSeconds) (int (add $sd.preStopSleepSeconds $sd.drainTimeoutSeconds $sd.requestTimeoutSeconds 5)) -}}
{{- fail "engine.terminationGracePeriodSeconds must be at least engine.shutdown.preStopSleepSeconds + drainTimeoutSeconds + requestTimeoutSeconds + 5" -}}
{{- end -}}
{{- if and (not .Values.oidc.studio.url) (not (regexMatch "/realms/[^/]+/?$" .Values.oidc.issuerUri)) -}}
{{- fail "oidc.studio.url and oidc.studio.realm are required when oidc.issuerUri is not of the form <url>/realms/<realm>" -}}
{{- end -}}
{{- end -}}

{{/* Studio /config.js, the document the image entrypoint writes under Compose. */}}
{{- define "abada.studioConfigJs" -}}
window.__ABADA_STUDIO_CONFIG__ = Object.freeze({
  apiUrl: {{ printf "%s/api" (include "abada.origin" .) | toJson }},
  oidcUrl: {{ include "abada.studioOidcUrl" . | toJson }},
  oidcRealm: {{ include "abada.studioOidcRealm" . | toJson }},
  oidcClientId: {{ .Values.oidc.studio.clientId | toJson }},
  starterWorkflowEnabled: {{ .Values.studio.starterWorkflowEnabled | toJson }}
});
{{- end -}}

{{/* One egress rule: TCP ports, to the listed peers (any destination when empty). */}}
{{- define "abada.egressRule" -}}
- ports:
  {{- range .ports }}
    - protocol: TCP
      port: {{ . }}
  {{- end }}
  {{- with .to }}
  to:
    {{- toYaml . | nindent 4 }}
  {{- end }}
{{- end }}

{{/* Database connection of the engine and of its migration Job. */}}
{{- define "abada.databaseEnv" -}}
- name: SPRING_DATASOURCE_URL
  value: {{ .Values.database.url | quote }}
- name: SPRING_DATASOURCE_USERNAME
  {{- if .Values.database.usernameKey }}
  valueFrom:
    secretKeyRef:
      name: {{ .Values.database.existingSecret }}
      key: {{ .Values.database.usernameKey }}
  {{- else }}
  value: {{ .Values.database.username | quote }}
  {{- end }}
- name: SPRING_DATASOURCE_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ .Values.database.existingSecret }}
      key: {{ .Values.database.passwordKey }}
{{- end -}}

{{/*
Whether the migration Job is a Helm hook. It is, except when the chart runs its
own development PostgreSQL (dev.enabled): a pre-install hook would run before
that database and its credentials Secret exist, so there the Job is an ordinary
resource of the release and the engine pods wait for it.
*/}}
{{- define "abada.migrationHook" -}}
{{- if not .Values.dev.enabled -}}true{{- end -}}
{{- end -}}
