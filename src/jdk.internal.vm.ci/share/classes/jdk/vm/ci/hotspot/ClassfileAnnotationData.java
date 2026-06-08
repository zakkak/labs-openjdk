/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package jdk.vm.ci.hotspot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads annotation attributes directly from a loaded class' classfile resource. This is a fallback
 * for HotSpot builds that predate {@link CompilerToVM#getRawAnnotationBytes}.
 */
final class ClassfileAnnotationData {
    private static final int CONSTANT_Utf8 = 1;
    private static final int CONSTANT_Integer = 3;
    private static final int CONSTANT_Float = 4;
    private static final int CONSTANT_Long = 5;
    private static final int CONSTANT_Double = 6;
    private static final int CONSTANT_Class = 7;
    private static final int CONSTANT_String = 8;
    private static final int CONSTANT_Fieldref = 9;
    private static final int CONSTANT_Methodref = 10;
    private static final int CONSTANT_InterfaceMethodref = 11;
    private static final int CONSTANT_NameAndType = 12;
    private static final int CONSTANT_MethodHandle = 15;
    private static final int CONSTANT_MethodType = 16;
    private static final int CONSTANT_Dynamic = 17;
    private static final int CONSTANT_InvokeDynamic = 18;
    private static final int CONSTANT_Module = 19;
    private static final int CONSTANT_Package = 20;

    private static final String RUNTIME_VISIBLE_ANNOTATIONS = "RuntimeVisibleAnnotations";
    private static final String RUNTIME_VISIBLE_PARAMETER_ANNOTATIONS = "RuntimeVisibleParameterAnnotations";
    private static final String RUNTIME_VISIBLE_TYPE_ANNOTATIONS = "RuntimeVisibleTypeAnnotations";
    private static final String ANNOTATION_DEFAULT = "AnnotationDefault";
    private static final String RECORD = "Record";
    private static final byte[] NO_CLASSFILE = new byte[0];

    private static final ClassValue<byte[]> CLASSFILE_BYTES = new ClassValue<>() {
        @Override
        protected byte[] computeValue(Class<?> type) {
            try {
                byte[] bytes = readClassfile0(type);
                return bytes == null ? NO_CLASSFILE : bytes;
            } catch (IOException e) {
                return NO_CLASSFILE;
            }
        }
    };

    private ClassfileAnnotationData() {
    }

    static byte[] getRawAnnotationBytes(char containerTag, Object container, int fieldOrRecordComponentIndex, int category) {
        try {
            HotSpotResolvedObjectTypeImpl holder = holder(containerTag, container);
            byte[] classfile = readClassfile(asJavaClass(holder));
            if (classfile == null) {
                return null;
            }
            Parser parser = new Parser(classfile);
            return switch (containerTag) {
                case 't' -> parser.getClassAttribute(attributeName(category));
                case 'm' -> {
                    HotSpotResolvedJavaMethodImpl method = (HotSpotResolvedJavaMethodImpl) container;
                    yield parser.getMethodAttribute(method.getName(), method.getSignature().toMethodDescriptor(), attributeName(category));
                }
                case 'f' -> {
                    HotSpotResolvedObjectTypeImpl fieldHolder = (HotSpotResolvedObjectTypeImpl) container;
                    HotSpotResolvedObjectTypeImpl.FieldInfo field = fieldHolder.getFieldInfo(fieldOrRecordComponentIndex);
                    yield parser.getFieldAttribute(field.getName(fieldHolder), field.getSignature(fieldHolder), attributeName(category));
                }
                case 'r' -> {
                    HotSpotResolvedJavaRecordComponent component = (HotSpotResolvedJavaRecordComponent) holder.getRecordComponents()
                                    .get(fieldOrRecordComponentIndex);
                    yield parser.getRecordComponentAttribute(component.getName(), component.getType().getName(), attributeName(category));
                }
                default -> null;
            };
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static HotSpotResolvedObjectTypeImpl holder(char containerTag, Object container) {
        return switch (containerTag) {
            case 't', 'f', 'r' -> (HotSpotResolvedObjectTypeImpl) container;
            case 'm' -> ((HotSpotResolvedJavaMethodImpl) container).getDeclaringClass();
            default -> throw new IllegalArgumentException("unknown annotation container tag: " + containerTag);
        };
    }

    private static String attributeName(int category) {
        return switch (category) {
            case CompilerToVM.DECLARED_ANNOTATIONS -> RUNTIME_VISIBLE_ANNOTATIONS;
            case CompilerToVM.PARAMETER_ANNOTATIONS -> RUNTIME_VISIBLE_PARAMETER_ANNOTATIONS;
            case CompilerToVM.TYPE_ANNOTATIONS -> RUNTIME_VISIBLE_TYPE_ANNOTATIONS;
            case CompilerToVM.ANNOTATION_MEMBER_VALUE -> ANNOTATION_DEFAULT;
            default -> throw new IllegalArgumentException("unknown annotation category: " + category);
        };
    }

    private static Class<?> asJavaClass(HotSpotResolvedObjectTypeImpl type) {
        return HotSpotJVMCIRuntime.runtime().reflection.asObject((HotSpotObjectConstantImpl) type.getJavaMirror(), Class.class);
    }

    private static byte[] readClassfile(Class<?> javaClass) {
        byte[] bytes = CLASSFILE_BYTES.get(javaClass);
        return bytes == NO_CLASSFILE ? null : bytes;
    }

    private static byte[] readClassfile0(Class<?> javaClass) throws IOException {
        if (javaClass.isPrimitive() || javaClass.isArray()) {
            return null;
        }
        String resourceName = javaClass.getName().replace('.', '/') + ".class";
        InputStream in = javaClass.getModule().getResourceAsStream(resourceName);
        if (in == null) {
            ClassLoader loader = javaClass.getClassLoader();
            in = loader == null ? ClassLoader.getSystemResourceAsStream(resourceName) : loader.getResourceAsStream(resourceName);
        }
        if (in == null) {
            in = javaClass.getResourceAsStream(javaClass.getSimpleName() + ".class");
        }
        if (in == null) {
            return null;
        }
        try (InputStream classfile = in) {
            return classfile.readAllBytes();
        }
    }

    private static final class Parser {
        private final Reader in;
        private final String[] utf8;
        private int fieldsStart;
        private int methodsStart;
        private int classAttributesStart;

        Parser(byte[] bytes) throws IOException {
            in = new Reader(bytes);
            if (in.readU4() != 0xCAFEBABE) {
                throw new IOException("not a classfile");
            }
            in.skip(4);
            int cpCount = in.readU2();
            utf8 = new String[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readU1();
                switch (tag) {
                    case CONSTANT_Utf8 -> utf8[i] = in.readUtf8();
                    case CONSTANT_Integer, CONSTANT_Float, CONSTANT_Fieldref, CONSTANT_Methodref, CONSTANT_InterfaceMethodref,
                                    CONSTANT_NameAndType, CONSTANT_Dynamic, CONSTANT_InvokeDynamic -> in.skip(4);
                    case CONSTANT_Long, CONSTANT_Double -> {
                        in.skip(8);
                        i++;
                    }
                    case CONSTANT_Class, CONSTANT_String, CONSTANT_MethodType, CONSTANT_Module, CONSTANT_Package -> in.skip(2);
                    case CONSTANT_MethodHandle -> in.skip(3);
                    default -> throw new IOException("unknown constant pool tag: " + tag);
                }
            }
            in.skip(6);
            skipU2Table();
            fieldsStart = in.position();
            skipMembers();
            methodsStart = in.position();
            skipMembers();
            classAttributesStart = in.position();
        }

        byte[] getClassAttribute(String attributeName) throws IOException {
            in.seek(classAttributesStart);
            return findAttribute(attributeName);
        }

        byte[] getFieldAttribute(String name, String descriptor, String attributeName) throws IOException {
            in.seek(fieldsStart);
            return findMemberAttribute(name, descriptor, attributeName);
        }

        byte[] getMethodAttribute(String name, String descriptor, String attributeName) throws IOException {
            in.seek(methodsStart);
            return findMemberAttribute(name, descriptor, attributeName);
        }

        byte[] getRecordComponentAttribute(String name, String descriptor, String attributeName) throws IOException {
            byte[] record = getClassAttribute(RECORD);
            if (record == null) {
                return null;
            }
            Reader recordReader = new Reader(record);
            int components = recordReader.readU2();
            for (int i = 0; i < components; i++) {
                String componentName = utf8(recordReader.readU2());
                String componentDescriptor = utf8(recordReader.readU2());
                int attributes = recordReader.readU2();
                for (int j = 0; j < attributes; j++) {
                    String componentAttributeName = utf8(recordReader.readU2());
                    int length = recordReader.readU4();
                    byte[] info = recordReader.readBytes(length);
                    if (name.equals(componentName) && descriptor.equals(componentDescriptor) && attributeName.equals(componentAttributeName)) {
                        return info;
                    }
                }
            }
            return null;
        }

        private void skipMembers() throws IOException {
            int count = in.readU2();
            for (int i = 0; i < count; i++) {
                in.skip(6);
                skipAttributes();
            }
        }

        private byte[] findMemberAttribute(String name, String descriptor, String attributeName) throws IOException {
            int count = in.readU2();
            for (int i = 0; i < count; i++) {
                in.skip(2);
                String memberName = utf8(in.readU2());
                String memberDescriptor = utf8(in.readU2());
                int attributes = in.readU2();
                for (int j = 0; j < attributes; j++) {
                    String memberAttributeName = utf8(in.readU2());
                    int length = in.readU4();
                    byte[] info = in.readBytes(length);
                    if (name.equals(memberName) && descriptor.equals(memberDescriptor) && attributeName.equals(memberAttributeName)) {
                        return info;
                    }
                }
            }
            return null;
        }

        private byte[] findAttribute(String attributeName) throws IOException {
            int attributes = in.readU2();
            for (int i = 0; i < attributes; i++) {
                String name = utf8(in.readU2());
                int length = in.readU4();
                byte[] info = in.readBytes(length);
                if (attributeName.equals(name)) {
                    return info;
                }
            }
            return null;
        }

        private void skipAttributes() throws IOException {
            int attributes = in.readU2();
            for (int i = 0; i < attributes; i++) {
                in.skip(2);
                in.skip(in.readU4());
            }
        }

        private void skipU2Table() throws IOException {
            in.skip(2 * in.readU2());
        }

        private String utf8(int index) throws IOException {
            String value = utf8[index];
            if (value == null) {
                throw new IOException("constant pool entry is not a UTF8 string: " + index);
            }
            return value;
        }
    }

    private static final class Reader {
        private final byte[] data;
        private int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        int position() {
            return pos;
        }

        void seek(int newPosition) throws IOException {
            if (newPosition < 0 || newPosition > data.length) {
                throw new IOException("classfile read out of bounds");
            }
            pos = newPosition;
        }

        int readU1() throws IOException {
            require(1);
            return data[pos++] & 0xFF;
        }

        int readU2() throws IOException {
            require(2);
            int result = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            pos += 2;
            return result;
        }

        int readU4() throws IOException {
            require(4);
            int result = ((data[pos] & 0xFF) << 24) |
                            ((data[pos + 1] & 0xFF) << 16) |
                            ((data[pos + 2] & 0xFF) << 8) |
                            (data[pos + 3] & 0xFF);
            pos += 4;
            return result;
        }

        String readUtf8() throws IOException {
            int length = readU2();
            require(length);
            String result = new String(data, pos, length, StandardCharsets.UTF_8);
            pos += length;
            return result;
        }

        byte[] readBytes(int length) throws IOException {
            require(length);
            byte[] result = new byte[length];
            System.arraycopy(data, pos, result, 0, length);
            pos += length;
            return result;
        }

        void skip(int length) throws IOException {
            require(length);
            pos += length;
        }

        private void require(int length) throws IOException {
            if (length < 0 || pos + length > data.length) {
                throw new IOException("classfile read out of bounds");
            }
        }
    }
}
