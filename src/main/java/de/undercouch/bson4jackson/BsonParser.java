package de.undercouch.bson4jackson;

import de.undercouch.bson4jackson.io.BoundedInputStream;
import de.undercouch.bson4jackson.io.ByteOrderUtil;
import de.undercouch.bson4jackson.io.CountingInputStream;
import de.undercouch.bson4jackson.io.LittleEndianInputStream;
import de.undercouch.bson4jackson.io.StaticBufferedInputStream;
import de.undercouch.bson4jackson.io.UnsafeByteArrayInputStream;
import de.undercouch.bson4jackson.types.Decimal128;
import de.undercouch.bson4jackson.types.JavaScript;
import de.undercouch.bson4jackson.types.ObjectId;
import de.undercouch.bson4jackson.types.Symbol;
import de.undercouch.bson4jackson.types.Timestamp;
import tools.jackson.core.Base64Variant;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamContext;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.Version;
import tools.jackson.core.base.ParserBase;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.io.ContentReference;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.json.JsonReadContext;
import tools.jackson.core.type.TypeReference;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serial;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads a BSON document from the provided input stream
 */
public class BsonParser extends ParserBase {
    /**
     * Defines toggable features
     */
    public enum Feature {
        /**
         * Honors the document length field when parsing, useful for when
         * reading from streams that may contain other content after the
         * document that will be read by something else.
         */
        HONOR_DOCUMENT_LENGTH;

        /**
         * @return the bit mask that identifies this feature
         */
        public int getMask() {
            return 1 << ordinal();
        }
    }

    /**
     * The features for this parser
     */
    protected int _bsonFeatures;

    /**
     * The input stream to read from
     */
    protected LittleEndianInputStream _in;

    /**
     * Counts the number of bytes read from {@link #_in}
     */
    protected CountingInputStream _counter;

    /**
     * The raw input stream passed in
     */
    protected InputStream _rawInputStream;

    /**
     * The position of the current token
     */
    protected int _tokenPos;

    /**
     * The Jackson read context for tracking parsing state
     */
    protected JsonReadContext _streamReadContext;

    /**
     * The current parser state
     */
    protected Context _currentContext;

    /**
     * Constructs a new parser
     * @param readCtxt the object read context
     * @param ctxt the Jackson IO context
     * @param jsonFeatures bit flag composed of bits that indicate which
     * {@link StreamReadFeature}s are enabled.
     * @param bsonFeatures bit flag composed of bits that indicate which
     * {@link Feature}s are enabled.
     * @param in the input stream to parse.
     */
    public BsonParser(ObjectReadContext readCtxt, IOContext ctxt, int jsonFeatures, int bsonFeatures, InputStream in) {
        super(readCtxt, ctxt, jsonFeatures);
        _streamReadContext = JsonReadContext.createRootContext(null);
        _bsonFeatures = bsonFeatures;
        _rawInputStream = in;
        // only initialize streams here if document length isn't going to be honored
        if (!isEnabled(Feature.HONOR_DOCUMENT_LENGTH)) {
            // wrap input stream into high-performance buffered input stream.
            // even wrap BufferedInputStream and ByteArrayInputStream because
            // their methods are synchronized. Our StaticBufferedInputStream
            // is not thread-safe and thus much faster.
            if (!(in instanceof UnsafeByteArrayInputStream)) {
                in = new StaticBufferedInputStream(in);
            }
            _counter = new CountingInputStream(in);
            _in = new LittleEndianInputStream(_counter);
        }
    }

    /**
     * Checks if a generator feature is enabled
     * @param f the feature
     * @return true if the given feature is enabled
     */
    protected boolean isEnabled(Feature f) {
        return (_bsonFeatures & f.getMask()) != 0;
    }

    @Override
    public boolean isExpectedStartArrayToken() {
        JsonToken t = _currToken;
        if (t == JsonToken.START_OBJECT) {
            // FIX FOR ISSUE #31:
            // if this method is called, this usually means the caller wants
            // to parse an array (i.e. this method is called by array
            // deserializers such as StringArrayDeserializer. If we're currently
            // at the start of an object, check if this object might as well
            // be an array (it's just a quick sanity check).
            boolean isarray;
            if (_in.markSupported()) {
                _in.mark(3);
                try {
                    // check the first key in the object. if it is '0' this
                    // could indeed be an array

                    // read type
                    byte tpe = _in.readByte();
                    if (tpe != BsonConstants.TYPE_END) {
                        // read key (CString)
                        if (_in.readByte() == '0' && _in.readByte() == '\0') {
                            // the object could indeed be an array!
                            isarray = true;
                        } else {
                            // the first key was not '0'. this can't be an array!
                            isarray = false;
                        }
                    } else {
                        // object is empty. it could be an empty array.
                        isarray = true;
                    }
                } catch (IOException e) {
                    // we cannot check. just assume it would work. the caller
                    // should know what he does.
                    isarray = true;
                } finally {
                    try {
                        _in.reset();
                    } catch (IOException re) {
                        throw new IllegalStateException("Could not reset input stream", re);
                    }
                }
            } else {
                // we cannot check. just assume it would work. the caller
                // should know what he does.
                isarray = true;
            }

            if (isarray) {
                // replace START_OBJECT token by START_ARRAY, update current context
                _currToken = JsonToken.START_ARRAY;
                _currentContext = _currentContext.copy(_currentContext.parent, true);
                return true;
            }
        }
        return super.isExpectedStartArrayToken();
    }

    @Override
    public void close() {
        try {
            if (isEnabled(StreamReadFeature.AUTO_CLOSE_SOURCE) && _in != null) {
                _in.close();
            }
        } catch (IOException e) {
            throw _wrapIOFailure(e);
        }
        super.close();
    }

    @Override
    public JsonToken nextToken() {
        try {
            Context ctx = _currentContext;
            if (_currToken == null && ctx == null) {
                try {
                    _currToken = handleNewDocument(false);
                } catch (EOFException e) {
                    // there is nothing more to read. indicate EOF
                    return null;
                }
            } else {
                _tokenPos = _counter.getPosition();
                if (ctx == null) {
                    if (_currToken == JsonToken.END_OBJECT || _currToken == JsonToken.END_ARRAY) {
                        // end of input
                        _currToken = null;
                        return null;
                    }
                    throw new StreamReadException(this, "Found element outside the document");
                }

                if (ctx.state == State.DONE) {
                    // next field
                    ctx.reset();
                }

                boolean readValue = true;
                if (ctx.state == State.FIELDNAME) {
                    readValue = false;
                    while (true) {
                        // read field name or end of document
                        ctx.type = _in.readByte();
                        if (ctx.type == BsonConstants.TYPE_END) {
                            // end of document
                            _currToken = ctx.array ? JsonToken.END_ARRAY : JsonToken.END_OBJECT;
                            _currentContext = _currentContext.parent;
                        } else if (ctx.type == BsonConstants.TYPE_UNDEFINED) {
                            // skip field name and then ignore this token
                            skipCString();
                            continue;
                        } else {
                            ctx.state = State.VALUE;
                            _currToken = JsonToken.PROPERTY_NAME;

                            if (ctx.array) {
                                // immediately read value of array element (discard field name)
                                readValue = true;
                                skipCString();
                                ctx.fieldName = null;
                            } else {
                                // read field name
                                ctx.fieldName = readCString();
                            }
                        }
                        break;
                    }
                }

                if (readValue) {
                    // parse element's value
                    switch (ctx.type) {
                        case BsonConstants.TYPE_DOUBLE:
                            ctx.value = _in.readDouble();
                            _currToken = JsonToken.VALUE_NUMBER_FLOAT;
                            break;

                        case BsonConstants.TYPE_STRING:
                            ctx.value = readString();
                            _currToken = JsonToken.VALUE_STRING;
                            break;

                        case BsonConstants.TYPE_DOCUMENT:
                            _currToken = handleNewDocument(false);
                            break;

                        case BsonConstants.TYPE_ARRAY:
                            _currToken = handleNewDocument(true);
                            break;

                        case BsonConstants.TYPE_BINARY:
                            _currToken = handleBinary();
                            break;

                        case BsonConstants.TYPE_OBJECTID:
                            ctx.value = readObjectId();
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_BOOLEAN:
                            boolean b = _in.readBoolean();
                            ctx.value = b;
                            _currToken = b ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE;
                            break;

                        case BsonConstants.TYPE_DATETIME:
                            ctx.value = new Date(_in.readLong());
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_NULL:
                            _currToken = JsonToken.VALUE_NULL;
                            break;

                        case BsonConstants.TYPE_REGEX:
                            _currToken = handleRegEx();
                            break;

                        case BsonConstants.TYPE_DBPOINTER:
                            _currToken = handleDBPointer();
                            break;

                        case BsonConstants.TYPE_JAVASCRIPT:
                            ctx.value = new JavaScript(readString());
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_SYMBOL:
                            ctx.value = readSymbol();
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_JAVASCRIPT_WITH_SCOPE:
                            _currToken = handleJavascriptWithScope();
                            break;

                        case BsonConstants.TYPE_INT32:
                            ctx.value = _in.readInt();
                            _currToken = JsonToken.VALUE_NUMBER_INT;
                            break;

                        case BsonConstants.TYPE_TIMESTAMP:
                            ctx.value = readTimestamp();
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_INT64:
                            ctx.value = _in.readLong();
                            _currToken = JsonToken.VALUE_NUMBER_INT;
                            break;

                        case BsonConstants.TYPE_DECIMAL128:
                            long low = _in.readLong();
                            long high = _in.readLong();
                            ctx.value = Decimal128.fromIEEE754BIDEncoding(high, low);
                            _currToken = JsonToken.VALUE_EMBEDDED_OBJECT;
                            break;

                        case BsonConstants.TYPE_MINKEY:
                            ctx.value = "MinKey";
                            _currToken = JsonToken.VALUE_STRING;
                            break;

                        case BsonConstants.TYPE_MAXKEY:
                            ctx.value = "MaxKey";
                            _currToken = JsonToken.VALUE_STRING;
                            break;

                        default:
                            throw new StreamReadException(this, "Unknown element type " + ctx.type);
                    }
                    ctx.state = State.DONE;
                }
            }
            return _currToken;
        } catch (IOException e) {
            throw _wrapIOFailure(e);
        }
    }

    /**
     * Can be called when a new embedded document is found. Reads the
     * document's header and creates a new context on the stack.
     * @param array true if the document is an embedded array
     * @return the json token read
     * @throws IOException if an I/O error occurs
     */
    protected JsonToken handleNewDocument(boolean array) throws IOException {
        if (_in == null) {
            // this means Feature.HONOR_DOCUMENT_LENGTH is enabled, and we
            // haven't yet started reading. Read the first int to find out the
            // length of the document.
            byte[] buf = new byte[Integer.SIZE / Byte.SIZE];
            int len = 0;
            while (len < buf.length) {
                int l = _rawInputStream.read(buf, len, buf.length - len);
                if (l == -1) {
                    throw new IOException("Not enough bytes for length of document");
                }
                len += l;
            }

            // wrap the input stream by a bounded stream, subtract buf.length from the
            // length because the size itself is included in the length
            int documentLength = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).getInt();
            InputStream in = new BoundedInputStream(_rawInputStream, documentLength - buf.length);

            // buffer if the raw input stream is not already buffered
            if (!(_rawInputStream instanceof BufferedInputStream)) {
                in = new StaticBufferedInputStream(in);
            }
            _counter = new CountingInputStream(in);
            _in = new LittleEndianInputStream(_counter);
        } else {
            // read document header (skip size, we're not interested)
            _in.readInt();
        }

        _currentContext = new Context(_currentContext, array);
        return array ? JsonToken.START_ARRAY : JsonToken.START_OBJECT;
    }

    /**
     * Reads binary data from the input stream
     * @return the json token read
     * @throws IOException if an I/O error occurs
     */
    protected JsonToken handleBinary() throws IOException {
        int size = _in.readInt();
        byte subtype = _in.readByte();
        Context ctx = getContext();
        switch (subtype) {
            case BsonConstants.SUBTYPE_BINARY_OLD:
                int size2 = _in.readInt();
                byte[] buf2 = new byte[size2];
                _in.readFully(buf2);
                ctx.value = buf2;
                break;

            case BsonConstants.SUBTYPE_UUID:
                long l1 = _in.readLong();
                long l2 = _in.readLong();
                ctx.value = new UUID(l1, l2);
                break;

            default:
                byte[] buf = new byte[size];
                _in.readFully(buf);
                ctx.value = buf;
                break;
        }

        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * Converts a BSON regex pattern string to a combined value of Java flags that
     * can be used in {@link Pattern#compile(String, int)}
     * @param pattern the regex pattern string
     * @return the Java flags
     * @throws StreamReadException if the pattern string contains a unsupported flag
     */
    protected int regexStrToFlags(String pattern) throws StreamReadException {
        int flags = 0;
        for (int i = 0; i < pattern.length(); ++i) {
            char c = pattern.charAt(i);
            switch (c) {
                case 'i':
                    flags |= Pattern.CASE_INSENSITIVE;
                    break;

                case 'm':
                    flags |= Pattern.MULTILINE;
                    break;

                case 's':
                    flags |= Pattern.DOTALL;
                    break;

                case 'u':
                    flags |= Pattern.UNICODE_CASE;
                    break;

                case 'l':
                case 'x':
                    // unsupported
                    break;

                default:
                    throw new StreamReadException(this, "Invalid regex");
            }
        }
        return flags;
    }

    /**
     * Reads and compiles a regular expression
     * @return the json token read
     * @throws IOException if an I/O error occurs
     */
    protected JsonToken handleRegEx() throws IOException {
        String regex = readCString();
        String pattern = readCString();
        getContext().value = Pattern.compile(regex, regexStrToFlags(pattern));
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * Reads a DBPointer from the stream
     * @return the json token read
     * @throws IOException if an I/O error occurs
     */
    protected JsonToken handleDBPointer() throws IOException {
        Map<String, Object> pointer = new LinkedHashMap<>();
        pointer.put("$ns", readString());
        pointer.put("$id", readObjectId());
        getContext().value = pointer;
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * Can be called when embedded javascript code with scope is found. Reads
     * the code and the embedded document.
     * @return the json token read
     * @throws IOException if an I/O error occurs
     */
    protected JsonToken handleJavascriptWithScope() throws IOException {
        // skip size
        _in.readInt();
        String code = readString();
        Map<String, Object> doc = readDocument();
        getContext().value = new JavaScript(code, doc);
        return JsonToken.VALUE_EMBEDDED_OBJECT;
    }

    /**
     * @return a null-terminated string read from the input stream
     * @throws IOException if the string could not be read
     */
    protected String readCString() throws IOException {
        return _in.readUTF(-1);
    }

    /**
     * Skips over a null-terminated string in the input stream
     * @throws IOException if an I/O error occurs
     */
    protected void skipCString() throws IOException {
        while (_in.readByte() != 0);
    }

    /**
     * Reads a string that consists of a integer denoting the number of bytes,
     * the bytes (including a terminating 0 byte)
     * @return the string
     * @throws IOException if the string could not be read
     */
    protected String readString() throws IOException {
        // read number of bytes
        int bytes = _in.readInt();
        if (bytes <= 0) {
            throw new IOException("Invalid number of string bytes");
        }
        String s;
        if (bytes > 1) {
            s = _in.readUTF(bytes - 1);
        } else {
            s = "";
        }
        // read terminating zero
        _in.readByte();
        return s;
    }

    /**
     * Reads a symbol object from the input stream
     * @return the symbol
     * @throws IOException if the symbol could not be read
     */
    protected Symbol readSymbol() throws IOException {
        return new Symbol(readString());
    }

    /**
     * Reads a timestamp object from the input stream
     * @return the timestamp
     * @throws IOException if the timestamp could not be read
     */
    protected Timestamp readTimestamp() throws IOException {
        int inc = _in.readInt();
        int time = _in.readInt();
        return new Timestamp(time, inc);
    }

    /**
     * Reads a ObjectID from the input stream
     * @return the ObjectID
     * @throws IOException if the ObjectID could not be read
     */
    protected ObjectId readObjectId() throws IOException {
        int timestamp = ByteOrderUtil.flip(_in.readInt());
        int randomValue1 = _in.readUnsignedByte() << 16 |
                _in.readUnsignedByte() << 8 | _in.readUnsignedByte();
        short randomValue2 = (short)(_in.readUnsignedByte() << 8 |
                _in.readUnsignedByte());
        int counter = _in.readUnsignedByte() << 16 |
                _in.readUnsignedByte() << 8 | _in.readUnsignedByte();
        return new ObjectId(timestamp, counter, randomValue1, randomValue2);
    }

    /**
     * Fully reads an embedded document, reusing this parser
     * @return the parsed document
     * @throws IOException if the document could not be read
     */
    protected Map<String, Object> readDocument() throws IOException {
        ObjectReadContext readCtxt = objectReadContext();
        if (readCtxt == null) {
            throw new IllegalStateException("Could not parse embedded document " +
                    "because BSON parser has no read context");
        }
        _currToken = handleNewDocument(false);
        return readCtxt.readValue(this, new TypeReference<Map<String, Object>>() {});
    }

    /**
     * @return the context of the current element
     * @throws IllegalStateException if there is no context
     */
    protected Context getContext() {
        if (_currentContext == null) {
            throw new IllegalStateException("Context unknown");
        }
        return _currentContext;
    }

    @Override
    public String currentName() {
        if (_currentContext == null) {
            return null;
        }
        return _currentContext.fieldName;
    }

    /**
     * @return the BSON type of the current element
     */
    public byte getCurrentBsonType() {
        if (_currentContext == null) {
            return BsonConstants.TYPE_UNDEFINED;
        }
        return _currentContext.type;
    }

    @Override
    public TokenStreamLocation currentTokenLocation() {
        return new BsonLocation(_ioContext.contentReference(), _tokenPos);
    }

    @Override
    public TokenStreamLocation currentLocation() {
        long pos = _counter != null ? _counter.getPosition() : 0L;
        return new BsonLocation(_ioContext.contentReference(), pos);
    }

    @Override
    public String getString() {
        if (_currentContext == null || _currentContext.state == State.FIELDNAME) {
            return null;
        }
        if (_currentContext.state == State.VALUE) {
            return _currentContext.fieldName;
        }
        return String.valueOf(_currentContext.value);
    }

    @Override
    public char[] getStringCharacters() {
        // not very efficient; that's why hasStringCharacters()
        // always returns false
        String s = getString();
        return s == null ? null : s.toCharArray();
    }

    @Override
    public int getStringLength() {
        String s = getString();
        return s == null ? 0 : s.length();
    }

    @Override
    public int getStringOffset() {
        return 0;
    }

    @Override
    public boolean hasStringCharacters() {
        // getStringCharacters is obviously not the most efficient way
        return false;
    }

    @Override
    public Number getNumberValue() {
        return (Number)getContext().value;
    }

    @Override
    public Number getNumberValueExact() {
        return getNumberValue();
    }

    @Override
    public Object getNumberValueDeferred() {
        return getNumberValue();
    }

    @Override
    public JsonParser.NumberType getNumberType() {
        if (_currentContext == null) {
            return null;
        }
        if (_currentContext.value instanceof Integer) {
            return NumberType.INT;
        } else if (_currentContext.value instanceof Long) {
            return NumberType.LONG;
        } else if (_currentContext.value instanceof BigInteger) {
            return NumberType.BIG_INTEGER;
        } else if (_currentContext.value instanceof Float) {
            return NumberType.FLOAT;
        } else if (_currentContext.value instanceof Double) {
            return NumberType.DOUBLE;
        } else if (_currentContext.value instanceof BigDecimal) {
            return NumberType.BIG_DECIMAL;
        }
        return null;
    }

    @Override
    public int getIntValue() {
        return ((Number)getContext().value).intValue();
    }

    @Override
    public long getLongValue() {
        return ((Number)getContext().value).longValue();
    }

    @Override
    public BigInteger getBigIntegerValue() {
        Number n = getNumberValue();
        if (n == null) {
            return null;
        }
        if (n instanceof Byte || n instanceof Integer ||
                n instanceof Long || n instanceof Short) {
            return BigInteger.valueOf(n.longValue());
        } else if (n instanceof Double || n instanceof Float) {
            return BigDecimal.valueOf(n.doubleValue()).toBigInteger();
        }
        return new BigInteger(n.toString());
    }

    @Override
    public float getFloatValue() {
        return ((Number)getContext().value).floatValue();
    }

    @Override
    public double getDoubleValue() {
        return ((Number)getContext().value).doubleValue();
    }

    @Override
    public BigDecimal getDecimalValue() {
        Number n = getNumberValue();
        if (n == null) {
            return null;
        }
        if (n instanceof Byte || n instanceof Integer ||
                n instanceof Long || n instanceof Short) {
            return BigDecimal.valueOf(n.longValue());
        } else if (n instanceof Double || n instanceof Float) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return new BigDecimal(n.toString());
    }

    @Override
    public byte[] getBinaryValue(Base64Variant b64variant) {
        return (byte[])getContext().value;
    }

    @Override
    public Object getEmbeddedObject() {
        return _currentContext != null ? _currentContext.value : null;
    }

    @Override
    protected void _handleEOF() throws StreamReadException {
        _reportInvalidEOF();
    }

    @Override
    public TokenStreamContext streamReadContext() {
        return _streamReadContext;
    }

    @Override
    public Object streamReadInputSource() {
        return _rawInputStream;
    }

    @Override
    public Version version() {
        return new Version(3, 0, 0, "", "de.undercouch", "bson4jackson");
    }

    @Override
    protected void _closeInput() throws IOException {
        _rawInputStream.close();
    }

    @Override
    protected int _parseIntValue() {
        // BSON values are already parsed, no lazy parsing needed
        return ((Number)_currentContext.value).intValue();
    }

    @Override
    protected void _parseNumericValue(int expType) {
        // BSON values are already parsed via other overridden methods
    }

    /**
     * Specifies what the parser is currently parsing (field name or value) or
     * if it is done with the current element
     */
    protected enum State {
        FIELDNAME,
        VALUE,
        DONE
    }

    /**
     * Information about the element currently begin parsed
     */
    protected static class Context {
        /**
         * The parent context (may be null if the context is the top-level one)
         */
        final Context parent;

        /**
         * True if the document currently being parsed is an array
         */
        final boolean array;

        /**
         * The bson type of the current element
         */
        byte type;

        /**
         * The field name of the current element
         */
        String fieldName;

        /**
         * The value of the current element
         */
        Object value;

        /**
         * The parsing state of the current token
         */
        State state = State.FIELDNAME;

        public Context(Context parent, boolean array) {
            this.parent = parent;
            this.array = array;
        }

        public void reset() {
            type = 0;
            fieldName = null;
            value = null;
            state = State.FIELDNAME;
        }

        /**
         * Creates a copy of this context, but sets new values for
         * {@link #parent} and {@link #array}
         * @param parent the new context's parent
         * @param array true if the document being parsed under the new
         * context is an array
         * @return the new context
         */
        public Context copy(Context parent, boolean array) {
            Context r = new Context(parent, array);
            r.type = type;
            r.fieldName = fieldName;
            r.value = value;
            r.state = state;
            return r;
        }
    }

    protected static class BsonLocation extends TokenStreamLocation {
        @Serial
        private static final long serialVersionUID = -5441597278886285168L;

        public BsonLocation(ContentReference srcRef, long totalBytes) {
            super(srcRef, totalBytes, -1, -1, -1);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(80);
            sb.append("[Source: ");
            if (contentReference().getRawContent() == null) {
                sb.append("UNKNOWN");
            } else {
                sb.append(contentReference().getRawContent().toString());
            }
            sb.append("; pos: ");
            sb.append(getByteOffset());
            sb.append(']');
            return sb.toString();
        }
    }
}
