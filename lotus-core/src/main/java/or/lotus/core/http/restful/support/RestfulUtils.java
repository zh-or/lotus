package or.lotus.core.http.restful.support;

import com.fasterxml.jackson.databind.JsonNode;
import or.lotus.core.common.Utils;
import or.lotus.core.http.RestfulApiException;
import or.lotus.core.http.restful.RestfulContext;
import or.lotus.core.http.restful.ann.Autowired;
import or.lotus.core.http.restful.ann.Parameter;
import or.lotus.core.http.restful.ann.Prop;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Time;
import java.util.*;

public class RestfulUtils {

    /** 如果t为true则抛出RestfulApiException异常 */
    public static void assets(boolean t, String msg) {
        if(t) {
            throw new RestfulApiException(msg);
        }
    }

    /** 如果对象为空则抛出RestfulApiException异常 */
    public static void assets(Object obj, String msg) {
        if(obj == null) {
            throw new RestfulApiException(msg);
        }
    }


    /** 如果字符串为null或长度为0则抛出RestfulApiException异常 */
    public static void assets(String str, String msg) {
        if(Utils.CheckNull(str)) {
            throw new RestfulApiException(msg);
        }
    }

    public static Object[] valueToArray(Class type, Object[] value) {
        Utils.assets(value == null, "value 为空");
        Utils.assets(type == null, "type 为空");

        Object[] res = (Object[]) Array.newInstance(type, value.length);
        for(int i = 0; i < value.length; i++) {
            res[i] = valueToType(type, value[i]);
        }
        return res;
    }

    public static Object valueToType(Class type, Object value) {
        if(value == null) {
            return null;
        }
        try {

            if (String.class == type) {
                return value.toString();
            } else if (boolean.class == type || Boolean.class == type) {
                return Boolean.parseBoolean(value.toString());
            }  else if (java.sql.Date.class == type) {
                return new Date(value.toString());
            } else if (java.sql.Time.class == type) {
                return Time.valueOf(value.toString());
            } /*else if (java.sql.Timestamp.class == type || java.util.Date.class == type) {
            return rs.getTimestamp(index);
        } */else if (type.isEnum()) {
                return Enum.valueOf(type, value.toString());
            } else {
                String val = value.toString();
                if(val.length() < 1) {
                    return null;
                }
                if (byte.class == type || Byte.class == type) {
                    return Byte.valueOf(val);
                } else if (short.class == type || Short.class == type) {

                    return Short.valueOf(val);
                } else if (int.class == type || Integer.class == type) {
                    return Integer.valueOf(val);
                } else if (long.class == type || Long.class == type) {
                    return Long.valueOf(val);
                } else if (float.class == type || Float.class == type) {
                    return Float.valueOf(val);
                } else if (double.class == type || Double.class == type) {
                    return Double.valueOf(val);
                } else if (BigDecimal.class == type) {
                    return new BigDecimal(val);
                }
            }
        } catch (Exception e) {
            //e.printStackTrace();
            //类型转换失败直接返回null
        }

        return null;
    }

    public static Object jsonValueToType(Class type, JsonNode value) {
        if(value.isMissingNode() || value.size() < 1) {
            return null;
        }
        if (String.class == type) {
            return value.asText();
        } else if (boolean.class == type || Boolean.class == type) {
            return value.asBoolean();
        } else if (byte.class == type || Byte.class == type) {
            return Byte.valueOf(value.asText());
        } else if (short.class == type || Short.class == type) {
            return Short.valueOf((short) value.asInt());
        } else if (int.class == type || Integer.class == type) {
            return value.asInt();
        } else if (long.class == type || Long.class == type) {
            return value.asLong();
        } else if (float.class == type || Float.class == type) {
            return (float) value.asDouble();
        } else if (double.class == type || Double.class == type) {
            return value.asDouble();
        } else if (BigDecimal.class == type) {
            return value.decimalValue();
        } else if(BigInteger.class == type) {
            return value.bigIntegerValue();
        } else if (java.sql.Date.class == type) {
            return new Date(value.toString());
        } else if (java.sql.Time.class == type) {
            return Time.valueOf(value.toString());
        } /*else if (java.sql.Timestamp.class == type || java.util.Date.class == type) {
            return rs.getTimestamp(index);
        } */else if (type.isEnum()) {
            return Enum.valueOf(type, value.toString());
        }

        return null;
    }

    public static boolean isBaseType(Class clazz) {
        return clazz == int.class
                || clazz == long.class
                || clazz == float.class
                || clazz == double.class
                || clazz == boolean.class
                || clazz == byte.class
                || clazz == char.class
                || clazz == short.class
                || clazz == String.class
                || clazz == Integer.class
                || clazz == Long.class
                || clazz == Float.class
                || clazz == Double.class
                || clazz == Boolean.class
                || clazz == Byte.class
                || clazz == Character.class
                || clazz == Short.class ;
    }
    // 使用不可变 Map 包装，保证线程安全且防止外部修改
    private static final Map<String, String> MIME_TYPE_MAP;

    static {
        Map<String, String> map = new HashMap<>(128); // 预估容量，减少扩容开销

        // --- text ---
        map.put("html", "text/html");
        map.put("htm", "text/html");
        map.put("shtml", "text/html");
        map.put("css", "text/css");
        map.put("xml", "text/xml");
        map.put("mml", "text/mathml");
        map.put("txt", "text/plain");
        map.put("jad", "text/vnd.sun.j2me.app-descriptor");
        map.put("wml", "text/vnd.wap.wml");
        map.put("htc", "text/x-component");

        // --- image ---
        map.put("gif", "image/gif");
        map.put("jpeg", "image/jpeg");
        map.put("jpg", "image/jpeg");
        map.put("avif", "image/avif");
        map.put("png", "image/png");
        map.put("svg", "image/svg+xml");
        map.put("svgz", "image/svg+xml");
        map.put("tif", "image/tiff");
        map.put("tiff", "image/tiff");
        map.put("wbmp", "image/vnd.wap.wbmp");
        map.put("webp", "image/webp");
        map.put("ico", "image/x-icon");
        map.put("jng", "image/x-jng");
        map.put("bmp", "image/x-ms-bmp");

        // --- font ---
        map.put("woff", "font/woff");
        map.put("woff2", "font/woff2");
        map.put("eot", "application/vnd.ms-fontobject");

        // --- application ---
        map.put("js", "application/javascript");
        map.put("atom", "application/atom+xml");
        map.put("rss", "application/rss+xml");
        map.put("jar", "application/java-archive");
        map.put("war", "application/java-archive");
        map.put("ear", "application/java-archive");
        map.put("json", "application/json");
        map.put("hqx", "application/mac-binhex40");
        map.put("doc", "application/msword");
        map.put("pdf", "application/pdf");
        map.put("ps", "application/postscript");
        map.put("eps", "application/postscript");
        map.put("ai", "application/postscript");
        map.put("rtf", "application/rtf");
        map.put("m3u8", "application/vnd.apple.mpegurl");
        map.put("kml", "application/vnd.google-earth.kml+xml");
        map.put("kmz", "application/vnd.google-earth.kmz");
        map.put("xls", "application/vnd.ms-excel");
        map.put("ppt", "application/vnd.ms-powerpoint");
        map.put("odg", "application/vnd.oasis.opendocument.graphics");
        map.put("odp", "application/vnd.oasis.opendocument.presentation");
        map.put("ods", "application/vnd.oasis.opendocument.spreadsheet");
        map.put("odt", "application/vnd.oasis.opendocument.text");
        map.put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        map.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        map.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        map.put("wmlc", "application/vnd.wap.wmlc");
        map.put("wasm", "application/wasm");
        map.put("7z", "application/x-7z-compressed");
        map.put("cco", "application/x-cocoa");
        map.put("jardiff", "application/x-java-archive-diff");
        map.put("jnlp", "application/x-java-jnlp-file");
        map.put("run", "application/x-makeself");
        map.put("pl", "application/x-perl");
        map.put("pm", "application/x-perl");
        map.put("prc", "application/x-pilot");
        map.put("pdb", "application/x-pilot");
        map.put("rar", "application/x-rar-compressed");
        map.put("rpm", "application/x-redhat-package-manager");
        map.put("sea", "application/x-sea");
        map.put("swf", "application/x-shockwave-flash");
        map.put("sit", "application/x-stuffit");
        map.put("tcl", "application/x-tcl");
        map.put("tk", "application/x-tcl");
        map.put("der", "application/x-x509-ca-cert");
        map.put("pem", "application/x-x509-ca-cert");
        map.put("crt", "application/x-x509-ca-cert");
        map.put("xpi", "application/x-xpinstall");
        map.put("xhtml", "application/xhtml+xml");
        map.put("xspf", "application/xspf+xml");
        map.put("zip", "application/zip");

        // --- application/octet-stream (二进制流) ---
        map.put("bin", "application/octet-stream");
        map.put("exe", "application/octet-stream");
        map.put("dll", "application/octet-stream");
        map.put("deb", "application/octet-stream");
        map.put("dmg", "application/octet-stream");
        map.put("iso", "application/octet-stream");
        map.put("img", "application/octet-stream");
        map.put("msi", "application/octet-stream");
        map.put("msp", "application/octet-stream");
        map.put("msm", "application/octet-stream");

        // --- audio ---
        map.put("mid", "audio/midi");
        map.put("midi", "audio/midi");
        map.put("kar", "audio/midi");
        map.put("mp3", "audio/mpeg");
        map.put("ogg", "audio/ogg");
        map.put("m4a", "audio/x-m4a");
        map.put("ra", "audio/x-realaudio");

        // --- video ---
        map.put("3gpp", "video/3gpp");
        map.put("3gp", "video/3gpp");
        map.put("ts", "video/mp2t");
        map.put("mp4", "video/mp4");
        map.put("mpeg", "video/mpeg");
        map.put("mpg", "video/mpeg");
        map.put("mov", "video/quicktime");
        map.put("webm", "video/webm");
        map.put("flv", "video/x-flv");
        map.put("m4v", "video/x-m4v");
        map.put("mng", "video/x-mng");
        map.put("asx", "video/x-ms-asf");
        map.put("asf", "video/x-ms-asf");
        map.put("wmv", "video/x-ms-wmv");
        map.put("avi", "video/x-msvideo");

        // 包装为不可变 Map，确保线程安全
        MIME_TYPE_MAP = Collections.unmodifiableMap(map);
    }

    public static String getMimeType(String charset, File fileUrl) {

        //String type = URLConnection.guessContentTypeFromName(fileUrl.getPath());

        String path = fileUrl.getPath();
        String suffix = "";
        int p = path.lastIndexOf(".");
        if (p != -1) {
            suffix = path.substring(p + 1, path.length()).toLowerCase();
        }
        String type = MIME_TYPE_MAP.get(suffix);
        if(type == null) {
            if(path.endsWith(".js")) {
                return "text/javascript; charset=" + charset;
            }
            if(path.endsWith(".css")) {
                return "text/css; charset=" + charset;
            }
            return "text/html; charset=" + charset;
        }
        return type;
    }

    public static Object getPropObject(RestfulContext context, Class<?> type, Prop prop) {
        String name = prop.value();
        if(!Utils.CheckNull(name)) {
            if(type.isArray()) {
                return  RestfulUtils.valueToArray(
                        type.getComponentType(),
                        context.getStringArrayConfig(name, prop.def())
                );
            } else if(type.isAssignableFrom(List.class)) {
                throw new RuntimeException("List 类型的属性暂不支持, 请使用数组 " + prop.value());
            } else {
                String ini;
                if(prop.random()) {
                    ini = context.getRandomStringConfig(name, prop.def());
                } else {
                    ini = context.getStringConfig(name, prop.def());
                }
                return RestfulUtils.valueToType(type, ini);
            }
        }
        return null;
    }

    public static Object injectPropAndInvokeMethod(RestfulContext context, Object obj, Method method) throws IllegalAccessException, InvocationTargetException {
        Class[] parameterTypes = method.getParameterTypes();
        int size = parameterTypes.length;
        Object[] parameters = new Object[size];

        for(int i = 0; i < size; i ++) {
            Class type = parameterTypes[i];
            Annotation[][] anns = method.getParameterAnnotations();
            parameters[i] = null;
            if(type.isInstance(context)) {
                parameters[i] = context;
            } else if(anns[i].length > 0) {
                for(Annotation a : anns[i]) {
                    Class annType = a.annotationType();
                    if(annType == Prop.class) {
                        Prop prop = (Prop) a;
                        parameters[i] = getPropObject(context, type, prop);
                        break;
                    }
                    if (annType == Autowired.class) {
                        Autowired autowired = (Autowired) a;
                        String name = autowired.value();
                        if(Utils.CheckNull(name)) {
                            //使用全限定名
                            name = type.getName();
                        }
                        parameters[i] = context.getBean(name);
                        break;
                    }
                }
            }
        }

        return method.invoke(obj, parameters);
    }

    /** 注入Bean到对象 */
    public static void injectBeansToObject(RestfulContext context, Object obj) throws IllegalAccessException {
        if(obj == null) {
            return;
        }
        Class clazz = obj.getClass();

        Field[] fields = clazz.getDeclaredFields();

        for(Field field : fields) {

            Autowired autowired = field.getAnnotation(Autowired.class);
            if(autowired != null) {
                String name = autowired.value();
                if(Utils.CheckNull(name)) {
                    //使用全限定名
                    name = field.getType().getName();
                }

                Object bean = context.getBean(name);
                if(bean != null) {
                    field.setAccessible(true);
                    field.set(obj, bean);
                } else {
                    throw new RuntimeException(String.format(
                            "%s 注入 %s 时 %s 还未注册, 请调整 Bean 的 order ",
                            clazz.getName(),
                            name,
                            name
                    ));
                }
            }

            Prop prop = field.getAnnotation(Prop.class);
            if(prop != null) {
                field.setAccessible(true);
                field.set(obj, getPropObject(context, field.getType(), prop));
            }

        }
    }
}
