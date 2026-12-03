# 🔊 Entrelineas

App Android que lee en voz alta, en español y con pausas naturales, páginas web, texto, PDF, documentos e imágenes con texto. Resalta la frase que se está leyendo y sigue leyendo con la pantalla apagada.

## Qué lee
- Texto pegado o escrito, y texto compartido desde otras apps
- Páginas web (solo el artículo, sin menús ni anuncios)
- PDF (con texto o escaneados), Word (.docx), OpenDocument, PowerPoint (.pptx), Excel (.xlsx), EPUB, HTML, TXT
- Imágenes y fotos de la cámara con texto (OCR; latino, chino, japonés, coreano)

## Cómo funciona
- Detecta el idioma de cada párrafo y lo traduce al español (ML Kit). La primera vez de cada idioma necesita internet para bajar su paquete; luego funciona sin conexión.
- Lee por frases, no palabra por palabra. Pausa corta en comas, media en punto y coma/dos puntos, larga en puntos y más larga entre párrafos.
- Limpia símbolos, enlaces y siglas en mayúsculas para que la voz no deletree.
- Resalta y subraya la frase actual. Tocar una frase = empezar a leer desde ahí.
- Servicio en primer plano con notificación (anterior, pausa, siguiente, cerrar), así que no se corta al apagar la pantalla.
- Velocidad ajustable (por defecto pausada) y selector de voz.

## Obtener el APK
1. Crea un repositorio en GitHub y sube todo el contenido de esta carpeta.
2. En la pestaña **Actions** se ejecuta «Compilar APK» solo (tarda unos minutos).
3. Descarga `Entrelineas.apk` desde **Releases** (o desde el artefacto de la ejecución) e instálalo.

El APK va firmado con una llave fija incluida en el proyecto, así que cada versión nueva se instala encima de la anterior.

## Consejos
- Necesitas una voz en español instalada: Ajustes → Texto a voz.
- Si tu teléfono corta la lectura al apagar la pantalla (Xiaomi, Huawei, Samsung…), quita la optimización de batería para esta app en Ajustes → Aplicaciones → Entrelineas → Batería → Sin restricciones.
