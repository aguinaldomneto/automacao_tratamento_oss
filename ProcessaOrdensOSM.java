import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Processamento em lote do "Accept/Complete" de ordens do OSM (XML API), sem interface grafica.
 *
 * Usa so classes padrao do Java 7 (HTTP e XML implementados aqui), sem depender de bibliotecas externas:
 *   - login: POST /login form-urlencoded, cookie = Set-Cookie ate o ';'
 *   - envio: POST /XMLAPI, text/xml;charset=ISO-8859-1, header Cookie
 *   - resposta: corpo lido em ISO-8859-1, linhas concatenadas, prefixo <?xml ...?> se faltar
 *   - raiz da resposta terminando em ".Error" = erro; code/desc no 1o filho
 *
 * Fluxo para cada ordem:
 *   1. GetOrder(orderId, histId, Accept=true) -> novo OrderHistID
 *   2. CompleteOrder(orderId, novoHistId, status) -> erro se *.Error
 *   3. Se o passo 2 falhar: ReceiveOrder(orderId, novoHistId) (rollback)
 *
 * Compativel com Java 7 (sem lambda / streams / APIs do Java 8).
 *
 * Uso (lote):
 *   java -cp . [-Dosm.status=sucesso] [-Dosm.dryRun=true] [-Dosm.envFile=.env] \
 *        ProcessaOrdensOSM ordens_pendentes.txt log.txt
 * Uso (teste com UMA ordem, sem arquivo de entrada):
 *   java -cp . ProcessaOrdensOSM --order 1234,5 log.txt     (aliases: -t, --test)
 *
 * Arquivo de entrada: uma ordem por linha no formato "orderid,histid".
 * Log (append): timestamp;orderId;histId;acao;resultado
 *
 * Configuracao: SOMENTE do arquivo .env (veja .env.example): OSM_URL, OSM_USER e OSM_PASS.
 * O .env nao pode ser legivel por grupo/outros (chmod 600). Endereco, usuario e senha nunca sao logados.
 *
 * Codigos de saida: 0 = todas OK (ou lista vazia); 1 = alguma ordem com erro;
 *                   2 = erro fatal (argumentos, .env, login).
 */
public class ProcessaOrdensOSM {

    /**
     * Status aplicado no CompleteOrder (o texto que o usuario digitava no popup
     * "Accept/Complete"). Pode ser sobrescrito sem recompilar com -Dosm.status=...
     */
    public static final String STATUS_PADRAO = "sucesso";

    /** Arquivo de configuracao (KEY=VALUE). Caminho via -Dosm.envFile; padrao ".env" no diretorio atual. */
    private static final String ENV_FILE_PADRAO = ".env";

    /** Tamanho maximo aceito para a resposta do servidor (caracteres). */
    private static final int MAX_RESPOSTA = 2000000;

    // Caminhos da XML API.
    private static final String XMLAPI_ROOT = "/OrderManagement/XMLAPI";
    private static final String XMLAPI_LOGIN = "/OrderManagement/XMLAPI/login";
    private static final String XMLAPI_LOGOUT = "/OrderManagement/XMLAPI/logout";
    private static final String CONTENT_TYPE_XML = "text/xml;charset=ISO-8859-1";
    private static final String CONTENT_TYPE_FORM = "application/x-www-form-urlencoded";
    private static final String NS = "urn:com:metasolv:oms:xmlapi:1";

    private static final Pattern LINHA_VALIDA = Pattern.compile("^[0-9]+,[0-9]+$");
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    private final String baseUrl;
    private final String username;
    private final String password;
    private final String status;
    private final boolean dryRun;
    private final PrintWriter log;

    /** Cookie da sessao OSM (null = nao logado). */
    private String cookie;

    private ProcessaOrdensOSM(String baseUrl, String username, String password, String status, boolean dryRun,
                              PrintWriter log) {
        this.baseUrl = baseUrl;
        this.username = username;
        this.password = password;
        this.status = status;
        this.dryRun = dryRun;
        this.log = log;
    }

    public static void main(String[] args) {
        // Modo teste (uma ordem): --order <orderid,histid> <arquivo_log>   (alias: -t / --test)
        // Modo lote (uso real):   <arquivo_ordens> <arquivo_log>
        String ordemUnica = null;
        String arqOrdens = null;
        String arqLog;
        if (args.length >= 1 && ("--order".equals(args[0]) || "-t".equals(args[0]) || "--test".equals(args[0]))) {
            if (args.length < 3) {
                uso();
                return;
            }
            ordemUnica = args[1];
            arqLog = args[2];
        } else {
            if (args.length < 2) {
                uso();
                return;
            }
            arqOrdens = args[0];
            arqLog = args[1];
        }

        String status = System.getProperty("osm.status", STATUS_PADRAO).trim();
        boolean dryRun = Boolean.parseBoolean(System.getProperty("osm.dryRun", "false"));

        PrintWriter log;
        try {
            log = new PrintWriter(new OutputStreamWriter(new FileOutputStream(arqLog, true), UTF8), true);
        } catch (IOException e) {
            System.err.println("Nao foi possivel abrir o log " + arqLog + ": " + e.getMessage());
            System.exit(2);
            return;
        }

        int codigo;
        try {
            codigo = executar(arqOrdens, ordemUnica, status, dryRun, log);
        } finally {
            log.flush();
            log.close();
        }
        System.exit(codigo);
    }

    private static void uso() {
        System.err.println("Uso (lote):  java -cp . ProcessaOrdensOSM <arquivo_ordens> <arquivo_log>");
        System.err.println("Uso (teste): java -cp . ProcessaOrdensOSM --order <orderid,histid> <arquivo_log>");
        System.exit(2);
    }

    private static int executar(String arqOrdens, String ordemUnica, String status, boolean dryRun,
                                PrintWriter log) {
        if (status.length() == 0 || status.indexOf('<') >= 0 || status.indexOf('>') >= 0
                || status.indexOf('&') >= 0) {
            // O <Status> vai direto no XML, sem escape; por isso esses caracteres sao bloqueados.
            escreve(log, "-", "-", "INICIO", "ERRO status invalido (vazio ou com < > &)");
            return 2;
        }

        Map<String, String> env;
        String baseUrl;
        try {
            env = carregaEnv(System.getProperty("osm.envFile", ENV_FILE_PADRAO));
            baseUrl = validaUrl(env.get("OSM_URL"));
        } catch (IOException e) {
            // mensagem montada aqui, sem conteudo do arquivo
            escreve(log, "-", "-", "CONFIG", "ERRO " + e.getMessage());
            return 2;
        }

        List<String[]> ordens;
        try {
            if (ordemUnica != null) {
                ordens = new ArrayList<>();
                adicionaLinha(ordemUnica, ordens, new LinkedHashSet<String>(), log);
                if (ordens.isEmpty()) {
                    return 2; // formato invalido ja logado
                }
                escreve(log, "-", "-", "INICIO", "OK modo teste: uma ordem via --order");
            } else {
                ordens = leOrdens(arqOrdens, log);
            }
        } catch (IOException e) {
            escreve(log, "-", "-", "LEITURA", "ERRO " + descreve(e));
            return 2;
        }

        if (ordens.isEmpty()) {
            escreve(log, "-", "-", "INICIO", "OK nenhuma ordem para processar");
            return 0;
        }

        ProcessaOrdensOSM proc = new ProcessaOrdensOSM(baseUrl, env.get("OSM_USER"), env.get("OSM_PASS"), status,
                dryRun, log);
        if (baseUrl.startsWith("http://")) {
            escreve(log, "-", "-", "CONFIG", "AVISO OSM_URL usa http (sem TLS): senha e sessao trafegam em texto claro");
        }
        escreve(log, "-", "-", "INICIO", "OK " + ordens.size() + " ordem(ns); status=" + status
                + "; configuracao: .env externo"
                + (dryRun ? "; DRY-RUN (nada sera enviado)" : ""));
        return proc.processaLote(ordens);
    }

    private int processaLote(List<String[]> ordens) {
        int ok = 0;
        int erro = 0;
        try {
            for (String[] o : ordens) {
                if (processaOrdem(o[0], o[1])) {
                    ok++;
                } else {
                    erro++;
                }
            }
        } catch (LoginException e) {
            escreve(log, "-", "-", "LOGIN", "ERRO " + descreve(e.getCause()) + " (lote interrompido)");
            return 2;
        } finally {
            logout();
            escreve(log, "-", "-", "FIM", "OK=" + ok + " ERRO=" + erro);
        }
        return erro == 0 ? 0 : 1;
    }

    /** @return true se a ordem foi completada com sucesso. */
    private boolean processaOrdem(String orderId, String histId) throws LoginException {
        if (dryRun) {
            escreve(log, orderId, histId, "DRY-RUN", "OK seria GetOrder(accept)+CompleteOrder(" + status + ")");
            return true;
        }

        conecta();

        // 1. Accept (GetOrder com Accept=true) -> novo OrderHistID
        String novoHist;
        String idAceito;
        try {
            Resposta resp = envia(getOrderRequest(orderId, histId, true));
            String[] ordem = parseOrderResponse(resp.dados);
            idAceito = ordem[0];
            novoHist = ordem[1];
            escreve(log, orderId, histId, "ACCEPT", "OK novoHistId=" + novoHist);
        } catch (Exception e) {
            escreve(log, orderId, histId, "ACCEPT", "ERRO " + descreve(e));
            descartaConexaoSeIO(e);
            return false;
        }

        // 2. Complete com o novo OrderHistID
        try {
            Resposta resp = envia(completeOrderRequest(idAceito, novoHist, status));
            parseResponse(resp.dados); // lanca OMSException se raiz termina em .Error
            escreve(log, orderId, novoHist, "COMPLETE", "OK status=" + status + " http=" + resp.mensagem);
            return true;
        } catch (Exception e) {
            escreve(log, orderId, novoHist, "COMPLETE", "ERRO " + descreve(e));
            descartaConexaoSeIO(e);
        }

        // 3. Falhou o complete: devolve a ordem (ReceiveOrder), como a GUI faz em tentaReceber.
        try {
            conecta();
            Resposta resp = envia(receiveOrderRequest(idAceito, novoHist));
            String[] recebida = parseOrderResponse(resp.dados);
            escreve(log, orderId, novoHist, "RECEIVE(rollback)", "OK histId=" + recebida[1]);
        } catch (LoginException e) {
            throw e;
        } catch (Exception e) {
            escreve(log, orderId, novoHist, "RECEIVE(rollback)", "ERRO " + descreve(e)
                    + " - ordem pode ter ficado aceita pelo usuario do robo");
            descartaConexaoSeIO(e);
        }
        return false;
    }

    // ============================== HTTP ==============================

    /** Login. Guarda o cookie de sessao. */
    private void conecta() throws LoginException {
        if (cookie != null) {
            return;
        }
        HttpURLConnection http = null;
        try {
            String corpo = encode("username") + "=" + encode(username) + "&" + encode("password") + "="
                    + encode(password);
            byte[] bytes = corpo.getBytes(LATIN1);
            http = (HttpURLConnection) new URL(baseUrl + XMLAPI_LOGIN).openConnection();
            http.setAllowUserInteraction(false);
            http.setDoOutput(true);
            http.setDoInput(true);
            http.setRequestMethod("POST");
            http.setRequestProperty("Content-Type", CONTENT_TYPE_FORM);
            http.setRequestProperty("Content-Length", String.valueOf(bytes.length));
            http.connect();
            try (OutputStream out = http.getOutputStream()) {
                out.write(bytes);
            }
            int code = http.getResponseCode();
            if (code != 200) {
                throw new IOException("HTTP response code != 200 OK : " + code);
            }
            String setCookie = http.getHeaderField("Set-Cookie");
            if (setCookie == null) {
                throw new IOException("Server did not return session cookie");
            }
            int i = setCookie.indexOf(';');
            cookie = i >= 0 ? setCookie.substring(0, i) : setCookie;
            descartaCorpo(http);
            escreve(log, "-", "-", "LOGIN", "OK (endereco e credencial: .env externo)");
        } catch (Exception e) {
            cookie = null;
            throw new LoginException(e);
        } finally {
            if (http != null) {
                http.disconnect();
            }
        }
    }

    /** Envia um XML e le a resposta. */
    private Resposta envia(String xml) throws IOException {
        if (cookie == null) {
            throw new IOException("sem sessao OSM");
        }
        byte[] bytes = xml.getBytes(LATIN1);
        HttpURLConnection http = (HttpURLConnection) new URL(baseUrl + XMLAPI_ROOT).openConnection();
        try {
            http.setAllowUserInteraction(false);
            http.setDoOutput(true);
            http.setDoInput(true);
            http.setRequestMethod("POST");
            http.setRequestProperty("Content-Type", CONTENT_TYPE_XML);
            http.setRequestProperty("Content-Length", String.valueOf(bytes.length));
            http.setRequestProperty("Cookie", cookie);
            http.connect();
            try (OutputStream out = http.getOutputStream()) {
                out.write(bytes);
            }
            Resposta r = new Resposta();
            r.codigo = http.getResponseCode();
            r.mensagem = http.getResponseMessage();
            if (r.codigo >= 400) {
                descartaErro(http);
                throw new IOException("HTTP " + r.codigo + " " + r.mensagem);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(http.getInputStream(), LATIN1))) {
                String linha;
                while ((linha = br.readLine()) != null) {
                    sb.append(linha); // concatena sem quebra de linha
                    if (sb.length() > MAX_RESPOSTA) {
                        throw new IOException("resposta do servidor maior que o limite de " + MAX_RESPOSTA);
                    }
                }
            }
            String dados = sb.toString();
            if (!dados.trim().startsWith("<?xml")) {
                dados = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>" + dados;
            }
            r.dados = dados;
            return r;
        } finally {
            http.disconnect();
        }
    }

    /** Logout: POST /logout com o cookie. Erros so sao logados. */
    private void logout() {
        if (cookie == null) {
            return;
        }
        HttpURLConnection http = null;
        try {
            http = (HttpURLConnection) new URL(baseUrl + XMLAPI_LOGOUT).openConnection();
            http.setDoOutput(true);
            http.setRequestMethod("POST");
            http.setRequestProperty("Cookie", cookie);
            http.setRequestProperty("Content-Length", "0");
            http.connect();
            http.getOutputStream().close();
            int code = http.getResponseCode();
            if (code >= 400) {
                descartaErro(http);
            } else {
                descartaCorpo(http);
            }
            escreve(log, "-", "-", "LOGOUT", "OK http=" + code);
        } catch (Exception e) {
            escreve(log, "-", "-", "LOGOUT", "ERRO " + descreve(e));
        } finally {
            cookie = null;
            if (http != null) {
                http.disconnect();
            }
        }
    }

    /** Erro de rede/HTTP: descarta a sessao para refazer login na proxima ordem. */
    private void descartaConexaoSeIO(Exception e) {
        if (e instanceof IOException) {
            logout();
        }
    }

    private static void descartaCorpo(HttpURLConnection http) {
        try (InputStream in = http.getInputStream()) {
            byte[] buf = new byte[4096];
            while (in.read(buf) >= 0) {
                // descarta
            }
        } catch (IOException e) {
            // irrelevante
        }
    }

    private static void descartaErro(HttpURLConnection http) {
        InputStream in = http.getErrorStream();
        if (in == null) {
            return;
        }
        try {
            byte[] buf = new byte[4096];
            while (in.read(buf) >= 0) {
                // descarta
            }
        } catch (IOException e) {
            // irrelevante
        } finally {
            try {
                in.close();
            } catch (IOException e) {
                // irrelevante
            }
        }
    }

    private static String encode(String s) throws IOException {
        return URLEncoder.encode(s, "ISO-8859-1");
    }

    static final class Resposta {
        int codigo;
        String mensagem;
        String dados;
    }

    // ============================== XML ==============================

    static String getOrderRequest(String orderId, String histId, boolean accept) {
        return "<GetOrder.Request xmlns=\"" + NS + "\"><OrderID>" + orderId + "</OrderID>"
                + "<OrderHistID>" + histId + "</OrderHistID><Accept>" + accept + "</Accept></GetOrder.Request>";
    }

    static String completeOrderRequest(String orderId, String histId, String status) {
        return "<CompleteOrder.Request xmlns=\"" + NS + "\"><OrderID>" + orderId + "</OrderID>"
                + "<OrderHistID>" + histId + "</OrderHistID>"
                + "<Status>" + status + "</Status></CompleteOrder.Request>";
    }

    static String receiveOrderRequest(String orderId, String histId) {
        return "<ReceiveOrder.Request xmlns=\"" + NS + "\"><OrderID>" + orderId + "</OrderID>"
                + "<OrderHistID>" + histId + "</OrderHistID></ReceiveOrder.Request>";
    }

    /** Devolve a raiz do XML; lanca OMSException "desc (code)" se raiz *.Error. */
    static Element parseResponse(String xml) throws OMSException {
        Element raiz;
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            // Protecao contra XXE: se o parser nao suportar alguma feature, a resposta e rejeitada
            // (cai no catch abaixo), nunca processada sem protecao.
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            DocumentBuilder b = f.newDocumentBuilder();
            raiz = b.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        } catch (Exception e) {
            throw new OMSException("Erro ao ler o XML", e);
        }
        raiz.normalize();
        if (raiz.getTagName().endsWith(".Error")) {
            String code = null;
            String desc = null;
            Node filho = primeiroElemento(raiz);
            if (filho != null) {
                NamedNodeMap at = filho.getAttributes();
                Node c = at.getNamedItem("code");
                Node d = at.getNamedItem("desc");
                code = c == null ? null : c.getNodeValue();
                desc = d == null ? null : d.getNodeValue();
            }
            throw new OMSException(desc + " (" + code + ")");
        }
        return raiz;
    }

    /** Devolve {OrderID, OrderHistID}. */
    static String[] parseOrderResponse(String xml) throws OMSException {
        Element raiz = parseResponse(xml);
        String id = textoDe(raiz, "OrderID");
        String hist = textoDe(raiz, "OrderHistID");
        if (id == null || hist == null) {
            throw new OMSException("resposta sem OrderID/OrderHistID");
        }
        try {
            // Order original guarda id como int e hist como long
            return new String[] {String.valueOf(Integer.parseInt(id.trim())), String.valueOf(Long.parseLong(hist.trim()))};
        } catch (NumberFormatException e) {
            throw new OMSException("OrderID/OrderHistID nao numerico na resposta", e);
        }
    }

    /** Primeiro elemento com esse nome (aceita tambem prefixo "x:Nome"); devolve o texto. */
    private static String textoDe(Element raiz, String nome) {
        NodeList l = raiz.getElementsByTagName("*");
        for (int i = 0; i < l.getLength(); i++) {
            Node n = l.item(i);
            String tag = n.getNodeName();
            if (tag.equals(nome) || tag.endsWith(":" + nome)) {
                return n.getTextContent();
            }
        }
        return null;
    }

    /** Primeiro filho que e elemento (pula nos de texto/espaco). */
    private static Node primeiroElemento(Element raiz) {
        for (Node n = raiz.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                return n;
            }
        }
        return null;
    }

    // ============================== arquivos ==============================

    /**
     * Le o .env no formato KEY=VALUE (linhas em branco e "#" sao ignoradas) e exige OSM_URL, OSM_USER e
     * OSM_PASS. Falha se o arquivo estiver legivel por grupo/outros. As mensagens de erro nunca incluem
     * valores do arquivo.
     */
    private static Map<String, String> carregaEnv(String caminho) throws IOException {
        File f = new File(caminho);
        if (!f.exists()) {
            throw new IOException("arquivo de configuracao " + caminho
                    + " nao encontrado (obrigatorio, veja .env.example)");
        }
        if (!f.isFile() || !f.canRead()) {
            throw new IOException("arquivo de configuracao " + caminho + " existe mas nao e legivel");
        }
        try {
            for (PosixFilePermission p : Files.getPosixFilePermissions(f.toPath())) {
                String nome = p.name();
                if (nome.startsWith("GROUP_") || nome.startsWith("OTHERS_")) {
                    throw new IOException("permissao de " + caminho + " muito aberta (use chmod 600)");
                }
            }
        } catch (UnsupportedOperationException e) {
            // sistema de arquivos sem permissoes POSIX: nao ha o que checar
        }
        Map<String, String> valores = new HashMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), UTF8))) {
            String l;
            while ((l = br.readLine()) != null) {
                if (l.length() > 0 && l.charAt(0) == '\uFEFF') {
                    l = l.substring(1); // BOM
                }
                l = l.trim();
                if (l.length() == 0 || l.charAt(0) == '#') {
                    continue;
                }
                int i = l.indexOf('=');
                if (i <= 0) {
                    throw new IOException("linha invalida em " + caminho + " (esperado CHAVE=VALOR)");
                }
                String valor = l.substring(i + 1).trim();
                if (valor.length() >= 2 && (valor.charAt(0) == '"' || valor.charAt(0) == '\'')
                        && valor.charAt(valor.length() - 1) == valor.charAt(0)) {
                    valor = valor.substring(1, valor.length() - 1);
                }
                valores.put(l.substring(0, i).trim(), valor);
            }
        }
        for (String chave : new String[] {"OSM_URL", "OSM_USER", "OSM_PASS"}) {
            String v = valores.get(chave);
            if (v == null || v.length() == 0) {
                throw new IOException(chave + " ausente ou vazio em " + caminho);
            }
        }
        return valores;
    }

    /** Aceita so http(s)://host[:porta], sem usuario, caminho ou query. Devolve a URL base normalizada. */
    private static String validaUrl(String url) throws IOException {
        try {
            URL u = new URL(url);
            String proto = u.getProtocol();
            boolean caminhoVazio = u.getPath().length() == 0 || "/".equals(u.getPath());
            if (!("http".equals(proto) || "https".equals(proto)) || u.getHost().length() == 0
                    || u.getUserInfo() != null || !caminhoVazio || u.getQuery() != null || u.getRef() != null) {
                throw new IOException("OSM_URL invalida (esperado http(s)://host:porta)");
            }
            return proto + "://" + u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : "");
        } catch (java.net.MalformedURLException e) {
            throw new IOException("OSM_URL invalida (esperado http(s)://host:porta)");
        }
    }

    private static List<String[]> leOrdens(String arquivo, PrintWriter log) throws IOException {
        List<String[]> lista = new ArrayList<>();
        Set<String> vistos = new LinkedHashSet<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(arquivo), UTF8))) {
            String linha;
            while ((linha = br.readLine()) != null) {
                adicionaLinha(linha, lista, vistos, log);
            }
        }
        return lista;
    }

    private static void adicionaLinha(String linha, List<String[]> lista, Set<String> vistos, PrintWriter log) {
        String l = linha.replace(" ", "").replace("\t", "").trim();
        if (l.length() == 0) {
            return;
        }
        if (!LINHA_VALIDA.matcher(l).matches()) {
            escreve(log, "-", "-", "LEITURA", "ERRO linha ignorada (formato invalido, esperado orderid,histid): " + l);
            return;
        }
        if (!vistos.add(l)) {
            return; // duplicada
        }
        int i = l.indexOf(',');
        lista.add(new String[] {l.substring(0, i), l.substring(i + 1)});
    }

    // ============================== log ==============================

    private static String descreve(Throwable t) {
        if (t == null) {
            return "erro desconhecido";
        }
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) {
            sb.append(": ").append(t.getMessage());
        }
        Throwable causa = t.getCause();
        if (causa != null && causa != t) {
            sb.append(" | causa ").append(causa.getClass().getSimpleName());
            if (causa.getMessage() != null) {
                sb.append(": ").append(causa.getMessage());
            }
        }
        return sb.toString();
    }

    private static synchronized void escreve(PrintWriter log, String orderId, String histId,
                                             String acao, String resultado) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        String linha = ts + ";" + limpa(orderId) + ";" + limpa(histId) + ";" + limpa(acao) + ";" + limpa(resultado);
        log.println(linha);
        System.out.println(linha);
    }

    /** Mantem uma linha por registro e o ';' apenas como separador. */
    private static String limpa(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\r', ' ').replace('\n', ' ').replace(';', ',');
    }

    // ============================== excecoes ==============================

    /** Erro devolvido pelo OSM ou resposta invalida. */
    static final class OMSException extends Exception {
        private static final long serialVersionUID = 1L;

        OMSException(String msg) {
            super(msg);
        }

        OMSException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }

    /** Falha de login: interrompe o lote (todas as ordens falhariam igual). */
    static final class LoginException extends Exception {
        private static final long serialVersionUID = 1L;

        LoginException(Throwable causa) {
            super(causa);
        }
    }
}
