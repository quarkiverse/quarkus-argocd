package io.quarkiverse.argocd.deployment.devservices;

import static io.quarkiverse.argocd.deployment.devservices.Utils.*;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.jboss.logging.Logger;

import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.ConfigBuilder;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkus.deployment.builditem.Startable;

/**
 * Installs Argo CD on the cluster started by the Kubernetes Dev Service.
 * <p>
 * The Kubernetes Dev Service is started lazily, after the build steps have been executed. The coordinates of the cluster
 * are consequently injected, as configuration properties, before this service is started.
 */
public class ArgocdDevService implements Startable {
    private static final Logger LOG = Logger.getLogger(ArgocdDevService.class);

    private static final String ARGOCD_DEX_SERVER_NAME = "argocd-dex-server";
    private static final String ARGOCD_NOTIFICATION_CONTROLLER_NAME = "argocd-notifications-controller";
    private static final String ARGOCD_APP_CONTROLLER_NAME = "argocd-application-controller";
    private static final String ARGOCD_APPLICATIONSET_CONTROLLER_NAME = "argocd-applicationset-controller";
    private static final String ARGOCD_SERVER_NAME = "argocd-server";
    private static final String ARGOCD_REDIS_NAME = "argocd-redis";
    private static final String ARGOCD_REPO_SERVER_NAME = "argocd-repo-server";
    private static final String ARGOCD_CMD_PARAMS_CM = "argocd-cmd-params-cm";
    private static final String ARGOCD_INITIAL_ADMIN_SECRET_NAME = "argocd-initial-admin-secret";

    private static final String KUBE_CONFIG_ENTRY_NAME = "quarkus-argocd-devservice";

    private final ArgocdDevServiceConfig argoConfig;

    private String apiServerUrl;
    private String caCertData;
    private String clientCertData;
    private String clientKeyData;

    private KubernetesClient client;
    private LocalPortForward portForward;
    private String kubeConfig;
    private String adminPassword;

    public ArgocdDevService(ArgocdDevServiceConfig argoConfig) {
        this.argoConfig = argoConfig;
    }

    public void setApiServerUrl(String apiServerUrl) {
        this.apiServerUrl = apiServerUrl;
    }

    public void setCaCertData(String caCertData) {
        this.caCertData = caCertData;
    }

    public void setClientCertData(String clientCertData) {
        this.clientCertData = clientCertData;
    }

    public void setClientKeyData(String clientKeyData) {
        this.clientKeyData = clientKeyData;
    }

    /**
     * @return the kube config, as YAML string, of the cluster where Argo CD is installed
     */
    public String getKubeConfig() {
        return kubeConfig;
    }

    public String getAdminPassword() {
        return adminPassword;
    }

    public String getControlPlaneNamespace() {
        return argoConfig.controlPlaneNamespace();
    }

    @Override
    public void start() {
        kubeConfig = Serialization.asYaml(createKubeConfig());

        if (argoConfig.debugEnabled()) {
            LOG.infof(">>> API URL: %s", apiServerUrl);
        }

        // Create the Kubernetes client using the Kube YAML Config
        client = new KubernetesClientBuilder()
                .withConfig(io.fabric8.kubernetes.client.Config.fromKubeconfig(kubeConfig))
                .build();

        // Pass the configuration parameters to the utility class
        Utils.setConfig(argoConfig);
        Utils.setKubernetesClient(client);

        // Wait till the DNS of the cluster is ready before installing Argo CD: some of its pods (e.g. argocd-redis) fail
        // and are restarted with an increasing delay when they are created too early after the start of the cluster
        waitTillPodSelectedByLabelsIsReady(Map.of("k8s-app", "kube-dns"), "kube-system");

        var ARGOCD_CONTROLLER_NAMESPACE = argoConfig.controlPlaneNamespace();
        // Install the Argocd resources from the YAML manifest file
        List<HasMetadata> items = client.load(Utils.fetchArgocdResourcesFromURL(argoConfig.version())).items();

        LOG.infof("Creating the argocd controller namespace: %s", ARGOCD_CONTROLLER_NAMESPACE);
        // @formatter:off
        client.namespaces()
            .resource(new NamespaceBuilder()
                .withNewMetadata()
                  .withName(ARGOCD_CONTROLLER_NAMESPACE)
                .endMetadata()
                .build())
            .create();
        // @formatter:on

        // Deploy the different resources: Service, CRD, Deployment, ConfigMap
        // EXCEPT: Notification & Dex server as non needed
        List<HasMetadata> filteredItems = items.stream()
                .filter(r -> !(r instanceof Deployment &&
                        (ARGOCD_DEX_SERVER_NAME.equals(r.getMetadata().getName())
                                || ARGOCD_NOTIFICATION_CONTROLLER_NAME.equals(r.getMetadata().getName()))))
                .collect(Collectors.toList());

        LOG.info("Deploying the argocd resources ...");
        for (HasMetadata item : filteredItems) {
            var res = client.resource(item).inNamespace(ARGOCD_CONTROLLER_NAMESPACE);
            res.create();
            assertNotNull(res);
        }

        // Patch the Argocd ConfigMap Command parameters
        // The parameter: insecure.server=true will run the Argocd server without TLS
        client.resources(ConfigMap.class)
                .inNamespace(ARGOCD_CONTROLLER_NAMESPACE)
                .withName(ARGOCD_CMD_PARAMS_CM)
                .edit(cm -> new ConfigMapBuilder(cm).addToData("insecure.server", "true").build());

        // Waiting till the pods are ready/running ...
        waitTillArgocdPodSelectedByLabelIsReady("app.kubernetes.io/name", ARGOCD_REDIS_NAME);
        waitTillArgocdPodSelectedByLabelIsReady("app.kubernetes.io/name", ARGOCD_REPO_SERVER_NAME);
        waitTillArgocdPodSelectedByLabelIsReady("app.kubernetes.io/name", ARGOCD_SERVER_NAME);
        waitTillArgocdPodSelectedByLabelIsReady("app.kubernetes.io/name", ARGOCD_APPLICATIONSET_CONTROLLER_NAME);
        waitTillArgocdPodIsReady(ARGOCD_APP_CONTROLLER_NAME + "-0");

        if (argoConfig.portForwardEnabled()) {
            // Port-forward the traffic from host port to pod's container's port
            Pod argocdServerPod = client.pods()
                    .inNamespace(ARGOCD_CONTROLLER_NAMESPACE)
                    .withLabel("app.kubernetes.io/name", ARGOCD_SERVER_NAME)
                    .list().getItems().get(0);

            LOG.info("Launch Port Forward ...");
            portForward = client.pods()
                    .resource(argocdServerPod)
                    .portForward(8080, Integer.parseInt(argoConfig.hostPort()));
            LOG.infof("Port forwarded to the host port: %d", portForward.getLocalPort());
        }

        if (argoConfig.debugEnabled()) {
            // List the pods running under the Argocd controller namespace
            client.resources(Pod.class)
                    .inNamespace(ARGOCD_CONTROLLER_NAMESPACE)
                    .list().getItems().stream().forEach(p -> {
                        LOG.infof("Pod : %s, status: %s", p.getMetadata().getName(),
                                p.getStatus().getConditions().get(0).getStatus());
                    });
        }

        // Get the argocd admin secret
        var encodedAdminPassword = client.resources(Secret.class)
                .inNamespace(ARGOCD_CONTROLLER_NAMESPACE).withName(ARGOCD_INITIAL_ADMIN_SECRET_NAME)
                .get().getData().get("password");
        adminPassword = new String(Base64.getDecoder().decode(encodedAdminPassword));
        LOG.infof("Argocd admin password : %s", adminPassword);

        LOG.infof("Created the argocd platform on %s ...", argoConfig.clusterType());
    }

    /**
     * Assemble the kube config of the cluster from the properties published by the Kubernetes Dev Service.
     */
    private Config createKubeConfig() {
        // @formatter:off
        return new ConfigBuilder()
                .withApiVersion("v1")
                .withKind("Config")
                .addNewCluster()
                  .withName(KUBE_CONFIG_ENTRY_NAME)
                  .withNewCluster()
                    .withServer(apiServerUrl)
                    .withCertificateAuthorityData(caCertData)
                  .endCluster()
                .endCluster()
                .addNewUser()
                  .withName(KUBE_CONFIG_ENTRY_NAME)
                  .withNewUser()
                    .withClientCertificateData(clientCertData)
                    .withClientKeyData(clientKeyData)
                  .endUser()
                .endUser()
                .addNewContext()
                  .withName(KUBE_CONFIG_ENTRY_NAME)
                  .withNewContext()
                    .withCluster(KUBE_CONFIG_ENTRY_NAME)
                    .withUser(KUBE_CONFIG_ENTRY_NAME)
                  .endContext()
                .endContext()
                .withCurrentContext(KUBE_CONFIG_ENTRY_NAME)
                .build();
        // @formatter:on
    }

    @Override
    public String getConnectionInfo() {
        return String.format("http://%s:%s", argoConfig.hostName(), argoConfig.hostPort());
    }

    /**
     * Argo CD runs on the cluster owned by the Kubernetes Dev Service and has no container of its own.
     */
    @Override
    public String getContainerId() {
        return null;
    }

    @Override
    public void close() throws IOException {
        LOG.info("Closing the argocd dev service ...");
        try {
            if (portForward != null) {
                portForward.close();
            }
        } finally {
            portForward = null;
            if (client != null) {
                client.close();
                client = null;
            }
        }
    }
}
