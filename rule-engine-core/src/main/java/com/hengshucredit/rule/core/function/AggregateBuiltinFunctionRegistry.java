package com.hengshucredit.rule.core.function;

import com.alibaba.qlexpress4.Express4Runner;
import com.alibaba.qlexpress4.runtime.function.QMethodFunction;
import com.alibaba.qlexpress4.runtime.function.CustomFunction;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 注册平台内置函数；重复调用保留已有绑定，方法身份与管理端共用同一来源。
 */
public final class AggregateBuiltinFunctionRegistry {
    private static final Map<String, Method> MANAGEMENT_METHODS = new ConcurrentHashMap<>();
    private static volatile boolean managementCatalogReady;

    private static final AggregateBuiltinFunctions DELEGATE = new AggregateBuiltinFunctions();
    private static final DecisionBuiltinFunctions DECISION_DELEGATE = new DecisionBuiltinFunctions();
    private static final DigestBuiltinFunctions DIGEST_DELEGATE = new DigestBuiltinFunctions();
    private static final RuntimeContextBuiltinFunctions RUNTIME_CONTEXT_DELEGATE = new RuntimeContextBuiltinFunctions();
    private static final RandomBuiltinFunctions RANDOM_DELEGATE = new RandomBuiltinFunctions();
    private static final ImageGeometryFunctions GEOMETRY_DELEGATE = new ImageGeometryFunctions();
    private static final ImageInputFunctions IMAGE_DELEGATE = new ImageInputFunctions();
    private static final Class<?>[] NO_ARGS = {};
    private static final Class<?>[] SINGLE_OBJECT = {Object.class};
    private static final Class<?>[] TWO_OBJECTS = {Object.class, Object.class};
    private static final Class<?>[] THREE_OBJECTS = {Object.class, Object.class, Object.class};
    private static final Class<?>[] SINGLE_STRING = {String.class};
    private static final Class<?>[] TWO_STRINGS = {String.class, String.class};
    private static final Class<?>[] STRING_STRING_DOUBLE = {String.class, String.class, double.class};
    private static final Class<?>[] STRING_DOUBLE = {String.class, double.class};
    private static final Class<?>[] STRING_DOUBLE_OBJECT = {String.class, double.class, Object.class};
    private static final Class<?>[] STRING_DOUBLE_DOUBLE = {String.class, double.class, double.class};
    private static final Class<?>[] THREE_STRINGS = {String.class, String.class, String.class};
    private static final Class<?>[] FOUR_STRINGS = {String.class, String.class, String.class, String.class};
    private static final Class<?>[] OBJECT_STRING = {Object.class, String.class};
    private static final Class<?>[] OBJECT_STRING_OBJECT = {Object.class, String.class, Object.class};
    private static final Class<?>[] OBJECT_STRING_STRING = {Object.class, String.class, String.class};
    private static final Class<?>[] OBJECT_DOUBLE = {Object.class, double.class};
    private static final Class<?>[] OBJECT_SIX_DOUBLES = {Object.class, double.class, double.class, double.class,
            double.class, double.class, double.class};
    private static final Class<?>[] OBJECT_DOUBLE_STRING = {Object.class, double.class, String.class};
    private static final Class<?>[] OBJECT_OBJECT_STRING = {Object.class, Object.class, String.class};
    private static final Class<?>[] STRING_OBJECT = {String.class, Object.class};
    private static final Class<?>[] TWO_STRINGS_OBJECT = {String.class, String.class, Object.class};
    private static final Class<?>[] STRING_OBJECT_STRING = {String.class, Object.class, String.class};
    private static final Class<?>[] STRING_STRING_STRING = {String.class, String.class, String.class};
    private static final Class<?>[] DOUBLE_STRING = {double.class, String.class};
    private static final Class<?>[] DOUBLE_DOUBLE = {double.class, double.class};
    private static final Class<?>[] DOUBLE_DOUBLE_DOUBLE = {double.class, double.class, double.class};
    private static final Class<?>[] DOUBLE_DOUBLE_DOUBLE_STRING = {double.class, double.class, double.class, String.class};
    private static final Class<?>[] DOUBLE_DOUBLE_DOUBLE_DOUBLE_STRING = {double.class, double.class, double.class, double.class, String.class};
    private static final String BAD_RATE_PDO = "scoreByBadRatePdo";
    private static final Method CURRENT_PDO_METHOD = badRatePdoMethod(double.class, double.class, Number.class,
            Number.class, double.class, double.class, String.class);
    private static final Method LEGACY_PDO_METHOD = badRatePdoMethod(DOUBLE_DOUBLE_DOUBLE_DOUBLE_STRING);
    private static final Class<?>[] OBJECT_VARARGS = {Object[].class};

    /**
     * 限制实例化，所有执行器与管理端共用函数实现和方法目录。
     */
    private AggregateBuiltinFunctionRegistry() {
    }

    /**
     * 注册平台函数；同名已存在时由 QLExpress 保留原绑定。
     *
     * @param runner QLExpress 执行器
     */
    public static void register(Express4Runner runner) {
        register(runner, true);
    }

    /**
     * 按运行环境安装内置方法、受管函数分发和固定版本访问入口。
     *
     * @param runner 目标运行器，null 时跳过
     * @param includeNetworkFunctions 是否同时开放可读取网络图片的函数
     */
    public static void register(Express4Runner runner, boolean includeNetworkFunctions) {
        if (runner == null) {
            return;
        }
        registerConfiguredMethods(runner, includeNetworkFunctions);
        if (includeNetworkFunctions) managementCatalogReady = true;
        ManagedFunctionInvoker.register(runner);
        ResourceVersionFunctions.register(runner);
    }

    /**
     * 登记脚本调用名与具体 Java 方法的对应关系，管理端单独建目录时无需运行器。
     *
     * @param runner 接收绑定的运行器，null 时只登记方法目录
     * @param includeNetworkFunctions 是否登记联网读取图片的函数
     */
    private static void registerConfiguredMethods(Express4Runner runner, boolean includeNetworkFunctions) {
        registerMethod(runner, "sum", DELEGATE, "sum", SINGLE_OBJECT);
        registerMethod(runner, "count", DELEGATE, "count", SINGLE_OBJECT);
        registerMethod(runner, "max", DELEGATE, "maxValues", OBJECT_VARARGS);
        registerMethod(runner, "min", DELEGATE, "minValues", OBJECT_VARARGS);
        registerMethod(runner, "avg", DELEGATE, "avg", SINGLE_OBJECT);
        registerMethod(runner, "isNull", DELEGATE, "isNull", SINGLE_OBJECT);
        registerMethod(runner, "isNotNull", DELEGATE, "isNotNull", SINGLE_OBJECT);
        registerMethod(runner, "isBlank", DELEGATE, "isBlank", SINGLE_OBJECT);
        registerMethod(runner, "isNotBlank", DELEGATE, "isNotBlank", SINGLE_OBJECT);
        registerMethod(runner, "containsValue", DELEGATE, "containsValue", TWO_OBJECTS);
        registerMethod(runner, "containsAnyValue", DELEGATE, "containsAnyValue", TWO_OBJECTS);
        registerMethod(runner, "containsAllValues", DELEGATE, "containsAllValues", TWO_OBJECTS);
        registerMethod(runner, "startsWithValue", DELEGATE, "startsWithValue", TWO_OBJECTS);
        registerMethod(runner, "endsWithValue", DELEGATE, "endsWithValue", TWO_OBJECTS);
        registerMethod(runner, "hasKey", DELEGATE, "hasKey", TWO_OBJECTS);
        registerMethod(runner, "hasMapValue", DELEGATE, "hasMapValue", TWO_OBJECTS);
        registerMethod(runner, "regexMatchValue", DELEGATE, "regexMatchValue", TWO_OBJECTS);
        registerMethod(runner, "containsElementValue", DELEGATE, "containsElementValue", TWO_OBJECTS);
        registerMethod(runner, "elementStartsWithValue", DELEGATE, "elementStartsWithValue", TWO_OBJECTS);
        registerMethod(runner, "elementEndsWithValue", DELEGATE, "elementEndsWithValue", TWO_OBJECTS);
        registerMethod(runner, "sizeOfValue", DELEGATE, "sizeOfValue", SINGLE_OBJECT);
        registerMethod(runner, "nvl", DELEGATE, "nvl", TWO_OBJECTS);
        registerMethod(runner, "roundScale", DELEGATE, "roundScale", THREE_OBJECTS);

        registerMethod(runner, "numAdd", DECISION_DELEGATE, "numAdd", DOUBLE_DOUBLE);
        registerMethod(runner, "numSub", DECISION_DELEGATE, "numSub", DOUBLE_DOUBLE);
        registerMethod(runner, "numMul", DECISION_DELEGATE, "numMul", DOUBLE_DOUBLE);
        registerMethod(runner, "numDiv", DECISION_DELEGATE, "numDiv", DOUBLE_DOUBLE_DOUBLE);
        registerMethod(runner, "numRound", DECISION_DELEGATE, "numRound", DOUBLE_DOUBLE);
        registerMethod(runner, "numAbs", DECISION_DELEGATE, "numAbs", new Class<?>[]{double.class});
        registerMethod(runner, "numPow", DECISION_DELEGATE, "numPow", DOUBLE_DOUBLE);
        registerMethod(runner, "numBetween", DECISION_DELEGATE, "numBetween", DOUBLE_DOUBLE_DOUBLE);
        registerMethod(runner, "numMax", DECISION_DELEGATE, "numMax", DOUBLE_DOUBLE);
        registerMethod(runner, "numMin", DECISION_DELEGATE, "numMin", DOUBLE_DOUBLE);
        registerMethod(runner, "numSin", DECISION_DELEGATE, "numSin", new Class<?>[]{double.class});
        registerMethod(runner, "numCos", DECISION_DELEGATE, "numCos", new Class<?>[]{double.class});
        registerMethod(runner, "numTan", DECISION_DELEGATE, "numTan", new Class<?>[]{double.class});
        registerMethod(runner, "numCot", DECISION_DELEGATE, "numCot", new Class<?>[]{double.class});
        registerMethod(runner, "numLn", DECISION_DELEGATE, "numLn", new Class<?>[]{double.class});
        registerMethod(runner, "numLog10", DECISION_DELEGATE, "numLog10", new Class<?>[]{double.class});
        registerMethod(runner, "numCeil", DECISION_DELEGATE, "numCeil", new Class<?>[]{double.class});
        registerMethod(runner, "numFloor", DECISION_DELEGATE, "numFloor", new Class<?>[]{double.class});
        registerMethod(runner, "cosineSimilarity", DECISION_DELEGATE, "cosineSimilarity", TWO_OBJECTS);
        registerMethod(runner, "facenoxLiveness", DECISION_DELEGATE, "facenoxLiveness", OBJECT_DOUBLE);
        registerMethod(runner, "facenoxLivenessList", DECISION_DELEGATE, "facenoxLivenessList", OBJECT_DOUBLE);
        registerMethod(runner, "imageDimensions", GEOMETRY_DELEGATE, "imageDimensions", SINGLE_STRING);
        registerMethod(runner, "pointSimilarityAffine", GEOMETRY_DELEGATE, "pointSimilarityAffine", TWO_OBJECTS);
        registerMethod(runner, "imageAffineCoverage", GEOMETRY_DELEGATE, "imageAffineCoverage", THREE_OBJECTS);
        registerMethod(runner, "imageTensorChw", GEOMETRY_DELEGATE, "imageTensorChw", STRING_OBJECT);
        registerMethod(runner, "requireCondition", DECISION_DELEGATE, "requireCondition", new Class<?>[]{boolean.class, String.class});
        registerMethod(runner, "isFiniteNumber", DECISION_DELEGATE, "isFiniteNumber", SINGLE_OBJECT);
        if (includeNetworkFunctions) registerMethod(runner, "imageToBase64", IMAGE_DELEGATE, "imageToBase64", STRING_DOUBLE);
        if (includeNetworkFunctions) registerMethod(runner, "imageToBase64WithOptions", IMAGE_DELEGATE, "imageToBase64WithOptions", STRING_DOUBLE_OBJECT);
        registerMethod(runner, "numRoundInteger", DECISION_DELEGATE, "numRoundInteger", new Class<?>[]{double.class});
        registerMethod(runner, "randomInt", RANDOM_DELEGATE, "randomInt", OBJECT_VARARGS);
        registerMethod(runner, "randomDecimal", RANDOM_DELEGATE, "randomDecimal", OBJECT_VARARGS);

        registerMethod(runner, "strLength", DECISION_DELEGATE, "strLength", SINGLE_STRING);
        registerMethod(runner, "strTrim", DECISION_DELEGATE, "strTrim", SINGLE_STRING);
        registerMethod(runner, "strContains", DECISION_DELEGATE, "strContains", TWO_STRINGS);
        registerMethod(runner, "strReplace", DECISION_DELEGATE, "strReplace", THREE_STRINGS);
        registerMethod(runner, "strRegexExtract", DECISION_DELEGATE, "strRegexExtract", STRING_STRING_DOUBLE);
        registerMethod(runner, "strSplit", DECISION_DELEGATE, "strSplit", TWO_STRINGS);
        registerMethod(runner, "strJoin", DECISION_DELEGATE, "strJoin", OBJECT_STRING);
        registerMethod(runner, "strSubstring", DECISION_DELEGATE, "strSubstring", STRING_DOUBLE_DOUBLE);
        registerMethod(runner, "strSubstringFrom", DECISION_DELEGATE, "strSubstringFrom", STRING_DOUBLE);
        registerMethod(runner, "strSubstringTo", DECISION_DELEGATE, "strSubstringTo", STRING_DOUBLE);
        registerMethod(runner, "strLower", DECISION_DELEGATE, "strLower", SINGLE_STRING);
        registerMethod(runner, "strUpper", DECISION_DELEGATE, "strUpper", SINGLE_STRING);
        registerMethod(runner, "strCharAt", DECISION_DELEGATE, "strCharAt", STRING_DOUBLE);
        registerMethod(runner, "strIndexOf", DECISION_DELEGATE, "strIndexOf", TWO_STRINGS);
        registerMethod(runner, "strLastIndexOf", DECISION_DELEGATE, "strLastIndexOf", TWO_STRINGS);
        registerMethod(runner, "strReplaceLiteral", DECISION_DELEGATE, "strReplaceLiteral", THREE_STRINGS);
        registerMethod(runner, "md5", DIGEST_DELEGATE, "md5", SINGLE_STRING);
        registerMethod(runner, "sha1", DIGEST_DELEGATE, "sha1", SINGLE_STRING);
        registerMethod(runner, "sha256", DIGEST_DELEGATE, "sha256", SINGLE_STRING);
        registerMethod(runner, "hmacSha256", DIGEST_DELEGATE, "hmacSha256", TWO_STRINGS);

        registerMethod(runner, "arrSize", DECISION_DELEGATE, "arrSize", SINGLE_OBJECT);
        registerMethod(runner, "arrGet", DECISION_DELEGATE, "arrGet", new Class<?>[]{Object.class, double.class});
        registerMethod(runner, "arrFirst", DECISION_DELEGATE, "arrFirst", SINGLE_OBJECT);
        registerMethod(runner, "arrLast", DECISION_DELEGATE, "arrLast", SINGLE_OBJECT);
        registerMethod(runner, "arrDistinct", DECISION_DELEGATE, "arrDistinct", SINGLE_OBJECT);
        registerMethod(runner, "arrSort", DECISION_DELEGATE, "arrSort", OBJECT_STRING);
        registerMethod(runner, "arrContains", DECISION_DELEGATE, "arrContains", TWO_OBJECTS);
        registerMethod(runner, "arrMax", DECISION_DELEGATE, "arrMax", SINGLE_OBJECT);
        registerMethod(runner, "arrMin", DECISION_DELEGATE, "arrMin", SINGLE_OBJECT);
        registerMethod(runner, "arrAdd", DECISION_DELEGATE, "arrAdd", TWO_OBJECTS);
        registerMethod(runner, "arrRemove", DECISION_DELEGATE, "arrRemove", TWO_OBJECTS);
        registerMethod(runner, "arrSortBy", DECISION_DELEGATE, "arrSortBy", OBJECT_STRING_STRING);
        registerMethod(runner, "arrPluck", DECISION_DELEGATE, "arrPluck", OBJECT_STRING);
        registerMethod(runner, "arrIsEmpty", DECISION_DELEGATE, "arrIsEmpty", SINGLE_OBJECT);

        registerMethod(runner, "jsonParse", DECISION_DELEGATE, "jsonParse", SINGLE_STRING);
        registerMethod(runner, "jsonGet", DECISION_DELEGATE, "jsonGet", OBJECT_STRING);
        registerMethod(runner, "jsonList", DECISION_DELEGATE, "jsonList", OBJECT_STRING);
        registerMethod(runner, "jsonExists", DECISION_DELEGATE, "jsonExists", OBJECT_STRING);
        registerMethod(runner, "jsonCount", DECISION_DELEGATE, "jsonCount", OBJECT_STRING);
        registerMethod(runner, "jsonSum", DECISION_DELEGATE, "jsonSum", OBJECT_STRING);
        registerMethod(runner, "jsonAvg", DECISION_DELEGATE, "jsonAvg", OBJECT_STRING);
        registerMethod(runner, "jsonMin", DECISION_DELEGATE, "jsonMin", OBJECT_STRING);
        registerMethod(runner, "jsonMax", DECISION_DELEGATE, "jsonMax", OBJECT_STRING);
        registerMethod(runner, "objGet", DECISION_DELEGATE, "objGet", OBJECT_STRING);
        registerMethod(runner, "objGetOrDefault", DECISION_DELEGATE, "objGetOrDefault", OBJECT_STRING_OBJECT);
        registerMethod(runner, "objHas", DECISION_DELEGATE, "objHas", OBJECT_STRING);
        registerMethod(runner, "objSize", DECISION_DELEGATE, "objSize", SINGLE_OBJECT);
        registerMethod(runner, "objKeys", DECISION_DELEGATE, "objKeys", SINGLE_OBJECT);
        registerMethod(runner, "objValues", DECISION_DELEGATE, "objValues", SINGLE_OBJECT);
        registerMethod(runner, "toJson", DECISION_DELEGATE, "toJson", SINGLE_OBJECT);
        registerMethod(runner, "mapPut", DECISION_DELEGATE, "mapPut", OBJECT_STRING_OBJECT);
        registerMethod(runner, "mapRemove", DECISION_DELEGATE, "mapRemove", OBJECT_STRING);
        registerMethod(runner, "mapHasKey", DECISION_DELEGATE, "mapHasKey", OBJECT_STRING);
        registerMethod(runner, "mapGet", DECISION_DELEGATE, "mapGet", OBJECT_STRING);
        registerMethod(runner, "mapSize", DECISION_DELEGATE, "mapSize", SINGLE_OBJECT);
        registerMethod(runner, "mapKeys", DECISION_DELEGATE, "mapKeys", SINGLE_OBJECT);
        registerMethod(runner, "mapValues", DECISION_DELEGATE, "mapValues", SINGLE_OBJECT);
        registerMethod(runner, "newMap", DECISION_DELEGATE, "newMap", NO_ARGS);
        registerMethod(runner, "newList", DECISION_DELEGATE, "newList", NO_ARGS);
        registerMethod(runner, "newLike", DECISION_DELEGATE, "newLike", SINGLE_OBJECT);
        registerMethod(runner, "toStringValue", DECISION_DELEGATE, "toStringValue", SINGLE_OBJECT);
        registerMethod(runner, "toNumberValue", DECISION_DELEGATE, "toNumberValue", SINGLE_OBJECT);
        registerMethod(runner, "toBooleanValue", DECISION_DELEGATE, "toBooleanValue", SINGLE_OBJECT);
        registerMethod(runner, "toListValue", DECISION_DELEGATE, "toListValue", SINGLE_OBJECT);
        registerMethod(runner, "toMapValue", DECISION_DELEGATE, "toMapValue", SINGLE_OBJECT);

        registerMethod(runner, "currentDate", DECISION_DELEGATE, "currentDate", NO_ARGS);
        registerMethod(runner, "currentDateTime", DECISION_DELEGATE, "currentDateTime", NO_ARGS);
        registerMethod(runner, "dateFormat", DECISION_DELEGATE, "dateFormat", OBJECT_STRING);
        registerMethod(runner, "dateConvert", DECISION_DELEGATE, "dateConvert", STRING_STRING_STRING);
        registerMethod(runner, "dateAdd", DECISION_DELEGATE, "dateAdd", OBJECT_DOUBLE_STRING);
        registerMethod(runner, "dateSub", DECISION_DELEGATE, "dateSub", OBJECT_DOUBLE_STRING);
        registerMethod(runner, "dateAddParts", DECISION_DELEGATE, "dateAddParts", OBJECT_SIX_DOUBLES);
        registerMethod(runner, "dateSubParts", DECISION_DELEGATE, "dateSubParts", OBJECT_SIX_DOUBLES);
        registerMethod(runner, "dateDiff", DECISION_DELEGATE, "dateDiff", OBJECT_OBJECT_STRING);
        registerMethod(runner, "dateAddYears", DECISION_DELEGATE, "dateAddYears", OBJECT_DOUBLE);
        registerMethod(runner, "dateAddMonths", DECISION_DELEGATE, "dateAddMonths", OBJECT_DOUBLE);
        registerMethod(runner, "dateAddDays", DECISION_DELEGATE, "dateAddDays", OBJECT_DOUBLE);
        registerMethod(runner, "dateAddHours", DECISION_DELEGATE, "dateAddHours", OBJECT_DOUBLE);
        registerMethod(runner, "dateAddMinutes", DECISION_DELEGATE, "dateAddMinutes", OBJECT_DOUBLE);
        registerMethod(runner, "dateAddSeconds", DECISION_DELEGATE, "dateAddSeconds", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubYears", DECISION_DELEGATE, "dateSubYears", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubMonths", DECISION_DELEGATE, "dateSubMonths", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubDays", DECISION_DELEGATE, "dateSubDays", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubHours", DECISION_DELEGATE, "dateSubHours", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubMinutes", DECISION_DELEGATE, "dateSubMinutes", OBJECT_DOUBLE);
        registerMethod(runner, "dateSubSeconds", DECISION_DELEGATE, "dateSubSeconds", OBJECT_DOUBLE);
        registerMethod(runner, "dateYear", DECISION_DELEGATE, "dateYear", SINGLE_OBJECT);
        registerMethod(runner, "dateMonth", DECISION_DELEGATE, "dateMonth", SINGLE_OBJECT);
        registerMethod(runner, "dateWeekday", DECISION_DELEGATE, "dateWeekday", SINGLE_OBJECT);
        registerMethod(runner, "dateDay", DECISION_DELEGATE, "dateDay", SINGLE_OBJECT);
        registerMethod(runner, "dateHour", DECISION_DELEGATE, "dateHour", SINGLE_OBJECT);
        registerMethod(runner, "dateMinute", DECISION_DELEGATE, "dateMinute", SINGLE_OBJECT);
        registerMethod(runner, "dateSecond", DECISION_DELEGATE, "dateSecond", SINGLE_OBJECT);
        registerMethod(runner, "dateDiffMillis", DECISION_DELEGATE, "dateDiffMillis", TWO_OBJECTS);
        registerMethod(runner, "dateDiffSeconds", DECISION_DELEGATE, "dateDiffSeconds", TWO_OBJECTS);
        registerMethod(runner, "dateDiffMinutes", DECISION_DELEGATE, "dateDiffMinutes", TWO_OBJECTS);
        registerMethod(runner, "dateDiffHours", DECISION_DELEGATE, "dateDiffHours", TWO_OBJECTS);
        registerMethod(runner, "dateDiffDays", DECISION_DELEGATE, "dateDiffDays", TWO_OBJECTS);
        registerMethod(runner, "dateDiffWeeks", DECISION_DELEGATE, "dateDiffWeeks", TWO_OBJECTS);
        registerMethod(runner, "dateDaysInMonths", DECISION_DELEGATE, "dateDaysInMonths", SINGLE_OBJECT);
        registerMethod(runner, "dateDaysOutsideMonths", DECISION_DELEGATE, "dateDaysOutsideMonths", SINGLE_OBJECT);
        registerMethod(runner, "dateDaysInSpecifiedMonths", DECISION_DELEGATE, "dateDaysInSpecifiedMonths", OBJECT_OBJECT_STRING);
        registerMethod(runner, "dateDaysOutsideSpecifiedMonths", DECISION_DELEGATE, "dateDaysOutsideSpecifiedMonths", OBJECT_OBJECT_STRING);
        registerMethod(runner, "dateToMillis", DECISION_DELEGATE, "dateToMillis", SINGLE_OBJECT);
        registerMethod(runner, "millisToDate", DECISION_DELEGATE, "millisToDate", DOUBLE_STRING);
        registerMethod(runner, "idCardBirthDate", DECISION_DELEGATE, "idCardBirthDate", SINGLE_STRING);
        registerMethod(runner, "idCardAge", DECISION_DELEGATE, "idCardAge", STRING_OBJECT_STRING);

        registerMethod(runner, "scoreByOdds", DECISION_DELEGATE, "scoreByOdds", DOUBLE_DOUBLE_DOUBLE_STRING);
        registerMethod(runner, "scoreByProbability", DECISION_DELEGATE, "scoreByProbability", DOUBLE_DOUBLE_DOUBLE_STRING);
        registerMethod(runner, "scoreByOddsPdo", DECISION_DELEGATE, "scoreByOddsPdo", DOUBLE_DOUBLE_DOUBLE_DOUBLE_STRING);
        MANAGEMENT_METHODS.putIfAbsent(BAD_RATE_PDO, CURRENT_PDO_METHOD);
        if (runner != null) runner.addFunction(BAD_RATE_PDO, bindNativeMethod(DECISION_DELEGATE, CURRENT_PDO_METHOD));
        registerMethod(runner, "setRuntimeValue", RUNTIME_CONTEXT_DELEGATE, "setRuntimeValue", STRING_OBJECT);
        registerMethod(runner, "currentRule", RUNTIME_CONTEXT_DELEGATE, "currentRule", NO_ARGS);
        registerMethod(runner, "currentRuleName", RUNTIME_CONTEXT_DELEGATE, "currentRuleName", NO_ARGS);
        registerMethod(runner, "currentMatchedConditions", RUNTIME_CONTEXT_DELEGATE, "currentMatchedConditions", NO_ARGS);
        registerMethod(runner, "sourceStatus", RUNTIME_CONTEXT_DELEGATE, "sourceStatus", FOUR_STRINGS);
        registerMethod(runner, "sourceStatusValue", RUNTIME_CONTEXT_DELEGATE, "sourceStatusValue", THREE_STRINGS);
        registerMethod(runner, "externalApiValue", RUNTIME_CONTEXT_DELEGATE, "externalApiValue", OBJECT_STRING);
        registerMethod(runner, "writeRuleList", RUNTIME_CONTEXT_DELEGATE, "writeRuleList", new Class<?>[]{String.class, Object.class});
        registerMethod(runner, "recordRuleSetItem", RUNTIME_CONTEXT_DELEGATE, "recordRuleSetItem", TWO_STRINGS_OBJECT);
        registerMethod(runner, "recordRuleSetSummary", RUNTIME_CONTEXT_DELEGATE, "recordRuleSetSummary", SINGLE_OBJECT);
    }

    /**
     * 按参数类型精确选取新旧坏账率 PDO 重载。
     *
     * @param types 方法参数类型序列
     * @return 对应的评分方法
     * @throws IllegalStateException 实现缺少约定的评分签名
     */
    private static Method badRatePdoMethod(Class<?>... types) {
        try {
            return DecisionBuiltinFunctions.class.getMethod(BAD_RATE_PDO, types);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("评分函数方法不存在", error);
        }
    }

    /**
     * 旧制品继续精确绑定五参数方法，新版入口也接受已保存的五参数位置调用。
     *
     * @param instance 已获授权的原生方法实例，静态方法可为 null
     * @param method 按定义签名解析的实际方法
     * @return 供引擎或制品绑定的函数目标
     */
    public static CustomFunction bindNativeMethod(Object instance, Method method) {
        var current = new QMethodFunction(instance, method);
        if (!CURRENT_PDO_METHOD.equals(method)) return current;
        var legacy = new QMethodFunction(instance, LEGACY_PDO_METHOD);
        return (context, args) -> {
            try {
                return (args.size() == LEGACY_PDO_METHOD.getParameterCount() ? legacy : current).call(context, args);
            } catch (java.lang.reflect.InvocationTargetException error) {
                if (error.getCause() instanceof IllegalArgumentException validation) throw validation;
                throw error;
            }
        };
    }

    /**
     * 逐项核验当前全局坏账率 PDO 实现，防止同名自定义函数误用旧签名兼容逻辑。
     *
     * @param code 函数编码
     * @param scope 函数作用域
     * @param projectId 所属项目 ID，全局定义为零
     * @param implType 实现类型
     * @param className 实现类全名
     * @param method 实现方法名
     * @param beanName 可选的 Bean 名
     * @param paramsJson 函数参数声明 JSON
     * @return 全局 Java 定义和当前 PDO 方法精确匹配时为 true
     */
    public static boolean isCurrentBadRatePdo(String code, String scope, Long projectId, String implType,
                                              String className, String method, String beanName, String paramsJson) {
        if (!BAD_RATE_PDO.equals(code) || !"GLOBAL".equals(scope) || !Long.valueOf(0).equals(projectId)
                || !"JAVA".equals(implType) || beanName != null || !DecisionBuiltinFunctions.class.getName().equals(className)) {
            return false;
        }
        try {
            return CURRENT_PDO_METHOD.equals(FunctionParameterContract.resolveMethod(DecisionBuiltinFunctions.class, method,
                    BAD_RATE_PDO, paramsJson));
        } catch (IllegalArgumentException invalidSignature) {
            return false;
        }
    }

    /**
     * 核对候选方法是否属于平台登记的签名，额外认可旧版五参数坏账率 PDO。
     *
     * @param code 管理端函数编码
     * @param method 实际解析的 Java 方法
     * @return 精确匹配现行或兼容签名时为 true
     */
    public static boolean isManagementMethod(String code, Method method) {
        return method.equals(managementMethod(code)) || BAD_RATE_PDO.equals(code) && LEGACY_PDO_METHOD.equals(method);
    }

    /**
     * 按签名绑定运行时入口，同时保存管理端声明的方法。极值和随机函数的脚本入口允许不同参数形式。
     *
     * @param runner 接收脚本入口的运行器，为空时仅建立目录
     * @param code 脚本调用名
     * @param delegate 函数实现对象
     * @param methodName 实际入口方法名
     * @param types 入口参数类型
     * @throws IllegalStateException 找不到约定的方法
     */
    private static void registerMethod(Express4Runner runner, String code, Object delegate, String methodName, Class<?>[] types) {
        try {
            Method actual = delegate.getClass().getMethod(methodName, types);
            Method managed = actual;
            // 平台入口允许额外调用形式；管理函数的 ID 引用仍精确绑定其声明方法。
            if (("max".equals(code) || "min".equals(code)) && delegate == DELEGATE) {
                managed = delegate.getClass().getMethod(code, Object.class);
            } else if (("randomInt".equals(code) || "randomDecimal".equals(code)) && delegate == RANDOM_DELEGATE) {
                managed = delegate.getClass().getMethod(code + "ForManagement", double.class, double.class, boolean.class, boolean.class);
            }
            MANAGEMENT_METHODS.putIfAbsent(code, managed);
            if (runner != null) runner.addFunction(code, new com.alibaba.qlexpress4.runtime.function.QMethodFunction(delegate, actual));
        } catch (NoSuchMethodException error) { throw new IllegalStateException("平台函数方法不存在: " + code, error); }
    }

    /**
     * 供管理端枚举平台提供的内置函数。
     *
     * @return 完成初始化后的只读函数编码集合
     */
    public static java.util.Set<String> managementCodes() {
        ensureManagementCatalog();
        return java.util.Set.copyOf(MANAGEMENT_METHODS.keySet());
    }

    /**
     * 按管理端编码查询平台登记的精确实现。
     *
     * @param code 函数编码
     * @return 对应的反射方法，未登记时为 null
     */
    public static Method managementMethod(String code) {
        ensureManagementCatalog();
        return code == null ? null : MANAGEMENT_METHODS.get(code);
    }

    /**
     * 在尚未创建完整执行器时按需建立管理方法目录，并发访问只初始化一次。
     */
    private static void ensureManagementCatalog() {
        if (!managementCatalogReady) {
            synchronized (AggregateBuiltinFunctionRegistry.class) {
                if (!managementCatalogReady) { registerConfiguredMethods(null, true); managementCatalogReady = true; }
            }
        }
    }

    /**
     * 按类名和参数声明解析候选实现，检查其是否与平台登记的方法一致。
     *
     * @param code 平台函数编码
     * @param className 候选实现类全名
     * @param methodName 候选方法名
     * @param paramsJson 声明参数的 JSON
     * @return 类与具体签名均匹配时为 true
     */
    public static boolean matchesManagementMethod(String code, String className, String methodName, String paramsJson) {
        Method expected = managementMethod(code);
        if (expected == null || !expected.getDeclaringClass().getName().equals(className)) return false;
        return isManagementMethod(code, FunctionParameterContract.resolveMethod(expected.getDeclaringClass(), methodName, code, paramsJson));
    }
}
